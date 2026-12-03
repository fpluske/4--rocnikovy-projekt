from dataclasses import dataclass
import logging
import ssl
from urllib.parse import urlparse

from ldap3 import BASE, NONE, SUBTREE, Connection, Server, Tls
from ldap3.core.exceptions import LDAPException
from ldap3.utils.conv import escape_filter_chars

from .models import DirectoryAuthConfig


logger = logging.getLogger("orbit.auth")


class DirectoryUnavailable(Exception):
    pass


@dataclass(frozen=True)
class DirectoryIdentity:
    username: str
    is_admin: bool | None


def _create_ldap_server(config: DirectoryAuthConfig) -> tuple[Server, bool]:
    parsed_url = urlparse(config.server_url)
    if parsed_url.scheme not in {"ldap", "ldaps"} or not parsed_url.hostname:
        raise DirectoryUnavailable("Neplatná URL LDAP serveru.")

    try:
        port = parsed_url.port
    except ValueError as error:
        raise DirectoryUnavailable("Neplatný port LDAP serveru.") from error
    use_ssl = parsed_url.scheme == "ldaps"
    if config.ignore_tls_errors:
        logger.warning(
            "LDAP TLS certificate verification is disabled; credentials may be exposed."
        )
        tls = Tls(validate=ssl.CERT_NONE)
    else:
        tls = Tls(validate=ssl.CERT_REQUIRED, valid_names=[parsed_url.hostname])
    return (
        Server(
            parsed_url.hostname,
            port=port or (636 if use_ssl else 389),
            use_ssl=use_ssl,
            tls=tls,
            get_info=NONE,
            connect_timeout=5,
        ),
        use_ssl,
    )


def _unbind_connection(connection: Connection, name: str) -> None:
    if connection.closed:
        return
    try:
        connection.unbind()
    except LDAPException as error:
        logger.warning("Failed to unbind LDAP %s connection: %s", name, error)


def _entry_attributes(entry: object) -> dict[str, list[str]]:
    attributes = getattr(entry, "entry_attributes_as_dict", {})
    return {
        str(name).casefold(): [
            str(value) for value in (values if isinstance(values, (list, tuple)) else [values])
        ]
        for name, values in attributes.items()
    }


def _is_admin_group_member(
    connection: Connection,
    group_dn: str,
    user_dn: str,
    username: str,
    member_of: list[str],
) -> bool:
    normalized_group_dn = group_dn.strip().casefold()
    if any(value.strip().casefold() == normalized_group_dn for value in member_of):
        return True

    found = connection.search(
        search_base=group_dn,
        search_filter="(objectClass=*)",
        search_scope=BASE,
        attributes=["member", "uniqueMember", "memberUid"],
        size_limit=1,
    )
    if not found or len(connection.entries) != 1:
        raise DirectoryUnavailable("Nastavená LDAP skupina adminů nebyla nalezena nebo není čitelná.")

    group_attributes = _entry_attributes(connection.entries[0])
    user_dn = user_dn.strip().casefold()
    if any(
        value.strip().casefold() == user_dn
        for attribute in ("member", "uniquemember")
        for value in group_attributes.get(attribute, [])
    ):
        return True
    return any(
        value.strip().casefold() == username.strip().casefold()
        for value in group_attributes.get("memberuid", [])
    )


def test_directory_connection(config: DirectoryAuthConfig, bind_password: str) -> None:
    server, use_ssl = _create_ldap_server(config)
    connection = Connection(
        server,
        user=config.bind_dn or None,
        password=bind_password or None,
        receive_timeout=5,
        raise_exceptions=True,
    )
    try:
        connection.open()
        if not use_ssl:
            connection.start_tls()
        if not connection.bind():
            raise DirectoryUnavailable("LDAP server odmítl bind účet.")
        if not connection.search(
            search_base=config.base_dn,
            search_filter="(objectClass=*)",
            search_scope=BASE,
            attributes=["1.1"],
            size_limit=1,
        ):
            raise DirectoryUnavailable("LDAP Base DN není dostupné.")
        if config.admin_group_dn:
            found = connection.search(
                search_base=config.admin_group_dn,
                search_filter="(objectClass=*)",
                search_scope=BASE,
                attributes=["member", "uniqueMember", "memberUid"],
                size_limit=1,
            )
            if not found or len(connection.entries) != 1:
                raise DirectoryUnavailable("Nastavená LDAP skupina adminů nebyla nalezena nebo není čitelná.")
    except LDAPException as error:
        result = getattr(error, "result", None)
        if isinstance(result, dict) and result.get("result") == 49:
            raise DirectoryUnavailable("Bind účet nebo jeho heslo není platné.") from error
        logger.exception("LDAP connection test failed.")
        raise DirectoryUnavailable(f"Nepodařilo se otestovat LDAP spojení: {error}") from error
    finally:
        _unbind_connection(connection, "test")


def authenticate_directory_user(
    config: DirectoryAuthConfig,
    username: str,
    password: str,
    bind_password: str,
) -> DirectoryIdentity | None:
    server, use_ssl = _create_ldap_server(config)
    search_connection = Connection(
        server,
        user=config.bind_dn or None,
        password=bind_password or None,
        receive_timeout=5,
        raise_exceptions=True,
    )
    user_connection = None
    try:
        search_connection.open()
        if not use_ssl:
            search_connection.start_tls()
        if not search_connection.bind():
            return None

        escaped_username = escape_filter_chars(username)
        search_filter = config.user_filter.replace("{username}", escaped_username)
        search_connection.search(
            search_base=config.base_dn,
            search_filter=search_filter,
            search_scope=SUBTREE,
            attributes=[config.username_attribute, "memberOf"],
            size_limit=2,
        )
        if len(search_connection.entries) != 1:
            return None

        entry = search_connection.entries[0]
        user_dn = entry.entry_dn
        directory_username = str(entry[config.username_attribute].value or username)
        user_connection = Connection(
            server,
            user=user_dn,
            password=password,
            receive_timeout=5,
            raise_exceptions=True,
        )
        user_connection.open()
        if not use_ssl:
            user_connection.start_tls()
        if user_connection.bind():
            admin_group_member = (
                _is_admin_group_member(
                    search_connection,
                    config.admin_group_dn,
                    user_dn,
                    directory_username,
                    _entry_attributes(entry).get("memberof", []),
                )
                if config.admin_group_dn
                else None
            )
            return DirectoryIdentity(directory_username, admin_group_member)
        return None
    except LDAPException as error:
        result = getattr(error, "result", None)
        if isinstance(result, dict) and result.get("result") == 49:
            return None
        logger.exception("LDAP directory operation failed.")
        raise DirectoryUnavailable("Nepodařilo se spojit s LDAP serverem.") from error
    finally:
        if user_connection is not None:
            _unbind_connection(user_connection, "user")
        _unbind_connection(search_connection, "search")
