import os
import ssl
import unittest
from types import SimpleNamespace
from unittest.mock import patch

os.environ["DATABASE_URL"] = "sqlite://"
os.environ["AUTH_SECRET"] = "test-secret-for-directory-auth"

from fastapi import HTTPException, Response
from ldap3.core.exceptions import LDAPException, LDAPSocketSendError

from app import main
from app.database import Base, SessionLocal, engine
from app.directory_auth import (
    DirectoryIdentity,
    DirectoryUnavailable,
    authenticate_directory_user,
    test_directory_connection,
)
from app.models import DirectoryAuthConfig, User, UserRole
from app.schemas import DirectoryAuthConfigUpdate, LoginCreate


class DirectoryAuthTests(unittest.TestCase):
    def setUp(self) -> None:
        Base.metadata.drop_all(bind=engine)
        Base.metadata.create_all(bind=engine)
        self.db = SessionLocal()

    def tearDown(self) -> None:
        self.db.close()

    def test_bind_password_is_encrypted_and_never_returned(self) -> None:
        plaintext = "service-account-password"
        config = DirectoryAuthConfig(
            id="default",
            enabled=False,
            server_url="",
            base_dn="",
            user_filter="(sAMAccountName={username})",
            username_attribute="sAMAccountName",
            bind_dn="",
            bind_password_encrypted=main.encrypt_directory_password(plaintext),
        )

        self.assertNotEqual(config.bind_password_encrypted, plaintext)
        self.assertEqual(main.decrypt_directory_password(config), plaintext)
        self.assertNotIn("bind_password", main.read_directory_config(config).model_dump())

    def test_admin_can_save_directory_config_without_exposing_bind_password(self) -> None:
        admin = User(
            username="admin",
            password_hash=main.password_digest("local-password"),
            role=UserRole.admin,
        )
        self.db.add(admin)
        self.db.commit()
        request = SimpleNamespace(state=SimpleNamespace(user=admin))
        update = DirectoryAuthConfigUpdate(
            enabled=True,
            server_url="ldaps://directory.example.com:636",
            base_dn="DC=example,DC=com",
            user_filter="(sAMAccountName={username})",
            username_attribute="sAMAccountName",
            bind_dn="CN=svc,DC=example,DC=com",
            bind_password="service-account-password",
            ignore_tls_errors=True,
            admin_group_dn="CN=Admins,DC=example,DC=com",
        )

        result = main.update_directory_auth_config(update, request, self.db)
        stored_config = self.db.get(DirectoryAuthConfig, "default")
        self.assertTrue(result.bind_password_configured)
        self.assertNotIn("bind_password", result.model_dump())
        self.assertNotEqual(stored_config.bind_password_encrypted, update.bind_password)
        self.assertEqual(main.decrypt_directory_password(stored_config), update.bind_password)
        self.assertTrue(stored_config.ignore_tls_errors)
        self.assertTrue(result.ignore_tls_errors)
        self.assertEqual(stored_config.admin_group_dn, "CN=Admins,DC=example,DC=com")
        self.assertEqual(result.admin_group_dn, "CN=Admins,DC=example,DC=com")

    def test_ldap_login_creates_and_reuses_directory_user(self) -> None:
        self.db.add(DirectoryAuthConfig(id="default", enabled=True))
        self.db.commit()

        identity = DirectoryIdentity("aduser", None)
        with patch.object(main, "authenticate_ldap", return_value=identity) as authenticate:
            first_login = main.login(LoginCreate(username="aduser", password="directory-password"), Response(), self.db)
            second_login = main.login(LoginCreate(username="aduser", password="directory-password"), Response(), self.db)

        self.assertEqual(first_login.auth_source, "ldap")
        self.assertEqual(first_login.role, "user")
        self.assertEqual(first_login.id, second_login.id)
        self.assertEqual(authenticate.call_count, 2)

    def test_ldap_admin_group_role_is_synchronized_on_each_login(self) -> None:
        self.db.add(
            DirectoryAuthConfig(
                id="default",
                enabled=True,
                admin_group_dn="CN=Admins,DC=example,DC=com",
            )
        )
        self.db.commit()
        identities = [
            DirectoryIdentity("aduser", True),
            DirectoryIdentity("aduser", False),
        ]

        with patch.object(main, "authenticate_ldap", side_effect=identities):
            first_login = main.login(
                LoginCreate(username="aduser", password="directory-password"),
                Response(),
                self.db,
            )
            first_role = first_login.role
            second_login = main.login(
                LoginCreate(username="aduser", password="directory-password"),
                Response(),
                self.db,
            )

        self.assertEqual(first_role, "admin")
        self.assertEqual(second_login.role, "user")
        self.assertEqual(self.db.get(User, first_login.id).role, UserRole.user)

    def test_local_username_collision_does_not_authenticate_against_ldap(self) -> None:
        self.db.add(
            User(
                username="existing",
                password_hash=main.password_digest("local-password"),
                auth_source="local",
            )
        )
        self.db.add(DirectoryAuthConfig(id="default", enabled=True))
        self.db.commit()

        with patch.object(main, "authenticate_ldap") as authenticate:
            with self.assertRaises(HTTPException) as error:
                main.login(LoginCreate(username="existing", password="wrong-password"), Response(), self.db)

        self.assertEqual(error.exception.status_code, 401)
        authenticate.assert_not_called()

    def test_ldap_login_uses_starttls_and_escapes_filter_input(self) -> None:
        class FakeEntry:
            entry_dn = "CN=aduser,DC=example,DC=com"

            def __getitem__(self, _attribute: str) -> SimpleNamespace:
                return SimpleNamespace(value="aduser")

        class FakeConnection:
            def __init__(
                self,
                *,
                entries: list | None = None,
                fail_unbind: bool = False,
                **_kwargs: object,
            ) -> None:
                self.entries = entries or []
                self.bound = False
                self.closed = False
                self.start_tls_calls = 0
                self.search_args: dict | None = None
                self.fail_unbind = fail_unbind
                self.unbind_attempted = False

            def open(self) -> None:
                self.closed = False

            def start_tls(self) -> None:
                self.start_tls_calls += 1

            def bind(self) -> bool:
                self.bound = True
                return True

            def search(self, **kwargs: object) -> None:
                self.search_args = kwargs

            def unbind(self) -> None:
                self.unbind_attempted = True
                if self.fail_unbind:
                    raise LDAPSocketSendError("socket closed")
                self.bound = False
                self.closed = True

        search_connection = FakeConnection(entries=[FakeEntry()], fail_unbind=True)
        user_connection = FakeConnection()
        config = DirectoryAuthConfig(
            server_url="ldap://directory.example.com",
            base_dn="DC=example,DC=com",
            user_filter="(sAMAccountName={username})",
            username_attribute="sAMAccountName",
            bind_dn="CN=svc,DC=example,DC=com",
        )
        with patch("app.directory_auth.Server"), patch(
            "app.directory_auth.Connection",
            side_effect=[search_connection, user_connection],
        ):
            result = authenticate_directory_user(config, "user*)(uid=*)", "user-password", "bind-password")

        self.assertEqual(result, DirectoryIdentity("aduser", None))
        self.assertEqual(search_connection.start_tls_calls, 1)
        self.assertEqual(user_connection.start_tls_calls, 1)
        self.assertIn(r"\2a\29\28", search_connection.search_args["search_filter"])
        self.assertTrue(search_connection.unbind_attempted)
        self.assertTrue(user_connection.closed)

    def test_ldap_group_membership_returns_admin_identity(self) -> None:
        user_dn = "uid=aduser,cn=users,dc=example,dc=com"
        group_dn = "cn=admins,cn=groups,dc=example,dc=com"

        class FakeEntry:
            entry_dn = user_dn
            entry_attributes_as_dict = {"uid": ["aduser"]}

            def __getitem__(self, _attribute: str) -> SimpleNamespace:
                return SimpleNamespace(value="aduser")

        class FakeGroupEntry:
            entry_attributes_as_dict = {"uniqueMember": [user_dn]}

        class FakeConnection:
            closed = False

            def __init__(self, *, entries: list | None = None, **_kwargs: object) -> None:
                self.entries = entries or []
                self.bound = False

            def open(self) -> None:
                pass

            def bind(self) -> bool:
                return True

            def search(self, **kwargs: object) -> bool:
                if kwargs["search_base"] == group_dn:
                    self.entries = [FakeGroupEntry()]
                return True

            def unbind(self) -> None:
                self.closed = True

        search_connection = FakeConnection(entries=[FakeEntry()])
        user_connection = FakeConnection()
        config = DirectoryAuthConfig(
            server_url="ldaps://directory.example.com",
            base_dn="DC=example,DC=com",
            user_filter="(uid={username})",
            username_attribute="uid",
            admin_group_dn=group_dn,
        )
        with patch("app.directory_auth.Server"), patch(
            "app.directory_auth.Connection",
            side_effect=[search_connection, user_connection],
        ):
            result = authenticate_directory_user(config, "aduser", "password", "")

        self.assertEqual(result, DirectoryIdentity("aduser", True))

    def test_unbind_error_does_not_mask_ldap_operation_error(self) -> None:
        class FakeConnection:
            closed = False

            def __init__(self, *_args: object, **_kwargs: object) -> None:
                pass

            def open(self) -> None:
                pass

            def start_tls(self) -> None:
                pass

            def bind(self) -> bool:
                raise LDAPException("original LDAP failure")

            def unbind(self) -> None:
                raise LDAPSocketSendError("cleanup failure")

        config = DirectoryAuthConfig(
            server_url="ldaps://directory.example.com",
            base_dn="DC=example,DC=com",
            user_filter="(sAMAccountName={username})",
            username_attribute="sAMAccountName",
        )
        with patch("app.directory_auth.Server"), patch(
            "app.directory_auth.Connection", side_effect=FakeConnection
        ):
            with self.assertRaises(DirectoryUnavailable) as error:
                authenticate_directory_user(config, "aduser", "password", "")

        self.assertEqual(str(error.exception.__cause__), "original LDAP failure")

    def test_connection_test_respects_tls_verification_setting(self) -> None:
        class FakeConnection:
            closed = False

            def open(self) -> None:
                pass

            def bind(self) -> bool:
                return True

            def search(self, **_kwargs: object) -> bool:
                return True

            def unbind(self) -> None:
                self.closed = True

        config = DirectoryAuthConfig(
            server_url="ldaps://directory.example.com",
            base_dn="DC=example,DC=com",
            ignore_tls_errors=True,
        )
        fake_connection = FakeConnection()
        with patch("app.directory_auth.Tls") as tls_factory, patch(
            "app.directory_auth.Server"
        ), patch("app.directory_auth.Connection", return_value=fake_connection):
            with self.assertLogs("orbit.auth", level="WARNING"):
                test_directory_connection(config, "")

        tls_factory.assert_called_once_with(validate=ssl.CERT_NONE)
        self.assertTrue(fake_connection.closed)

    def test_admin_can_test_saved_directory_configuration(self) -> None:
        admin = User(
            username="admin",
            password_hash=main.password_digest("local-password"),
            role=UserRole.admin,
        )
        config = DirectoryAuthConfig(
            id="default",
            enabled=True,
            server_url="ldaps://directory.example.com",
            base_dn="DC=example,DC=com",
            bind_dn="CN=svc,DC=example,DC=com",
            bind_password_encrypted=main.encrypt_directory_password("bind-password"),
            ignore_tls_errors=True,
            admin_group_dn="CN=Admins,DC=example,DC=com",
        )
        self.db.add_all([admin, config])
        self.db.commit()
        request = SimpleNamespace(state=SimpleNamespace(user=admin))

        with patch.object(main, "test_directory_connection") as test_connection:
            result = main.test_directory_auth_config(request, self.db)

        self.assertTrue(result.success)
        test_connection.assert_called_once()
        tested_config, tested_password = test_connection.call_args.args
        self.assertTrue(tested_config.ignore_tls_errors)
        self.assertEqual(tested_config.admin_group_dn, "CN=Admins,DC=example,DC=com")
        self.assertEqual(tested_password, "bind-password")


if __name__ == "__main__":
    unittest.main()
