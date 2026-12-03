import ssl
from urllib.parse import urlparse

from ldap3 import NONE, SUBTREE, Connection, Server, Tls
from ldap3.core.exceptions import LDAPException
from ldap3.utils.conv import escape_filter_chars

from .models import DirectoryAuthConfig


class DirectoryUnavailable(Exception):
    pass


def authenticate_directory_user(
    config: DirectoryAuthConfig,
    username: str,
    password: str,
    bind_password: str,
) -> str | None:
    parsed_url = urlparse(config.server_url)
    if parsed_url.scheme not in {"ldap", "ldaps"} or not parsed_url.hostname:
        raise DirectoryUnavailable("Neplatná URL LDAP serveru.")

    try:
        port = parsed_url.port
    except ValueError as error:
        raise DirectoryUnavailable("Neplatný port LDAP serveru.") from error
    use_ssl = parsed_url.scheme == "ldaps"
    server = Server(
        parsed_url.hostname,
        port=port or (636 if use_ssl else 389),
        use_ssl=use_ssl,
        tls=Tls(validate=ssl.CERT_REQUIRED, valid_names=[parsed_url.hostname]),
        get_info=NONE,
        connect_timeout=5,
    )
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
            attributes=[config.username_attribute],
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
            return directory_username
        return None
    except LDAPException as error:
        result = getattr(error, "result", None)
        if isinstance(result, dict) and result.get("result") == 49:
            return None
        raise DirectoryUnavailable("Nepodařilo se spojit s LDAP serverem.") from error
    finally:
        if user_connection is not None and not user_connection.closed:
            user_connection.unbind()
        if not search_connection.closed:
            search_connection.unbind()
