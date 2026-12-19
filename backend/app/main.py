from datetime import datetime, timedelta, timezone
import base64
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import tempfile
import threading
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import quote, urlparse

from cryptography.fernet import Fernet, InvalidToken
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from fastapi import Depends, FastAPI, HTTPException, Query, Request, Response, status
from fastapi import WebSocket, WebSocketDisconnect
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from sqlalchemy import desc, inspect, select, text
from sqlalchemy.exc import IntegrityError, SQLAlchemyError
from sqlalchemy.orm import Session

from .config import settings
from .database import Base, SessionLocal, engine, get_db
from .directory_auth import (
    DirectoryIdentity,
    DirectoryUnavailable,
    authenticate_directory_user,
    test_directory_connection,
)
from .models import (
    AuditEvent, Command, CommandStatus, CommandType, Device, DeviceStatus, DirectoryAuthConfig,
    EventType, PairingRequest, PairingStatus, SecurityPinConfig, UpdatePackage, User, UserRole, DeviceGroup,
)
from .schemas import (
    AuthStatus, DirectoryAuthConfigRead, DirectoryAuthConfigUpdate, DirectoryAuthTestResult, LoginCreate,
    PasswordChange, SetupCreate, UserCreate, UserRead, UserRoleUpdate,
    CommandUpdate,
    CommandCreate, CommandRead, DeviceCreate, DeviceHeartbeat, DeviceRead, EventRead, HealthRead,
    PairingConfirm, PairingDiscovery, PairingRead, UpdatePackageRead, DeviceGroupCreate, DeviceGroupRead,
    DeviceDeregister, DeviceDeregistrationChallengeRead, DeviceHeartbeatRead, PairingSecurityPinRead,
    SecurityPinRead, SecurityPinUpdate,
)

Base.metadata.create_all(bind=engine)


def ensure_device_status_columns() -> None:
    columns = {column["name"] for column in inspect(engine).get_columns("devices")}
    with engine.begin() as connection:
        if "horizon_os_version" not in columns:
            connection.execute(text("ALTER TABLE devices ADD COLUMN horizon_os_version VARCHAR(120)"))
        if "horizon_os_update_pending" not in columns:
            connection.execute(text(
                "ALTER TABLE devices ADD COLUMN horizon_os_update_pending BOOLEAN NOT NULL DEFAULT FALSE"
            ))
        if "left_controller_battery_percent" not in columns:
            connection.execute(text(
                "ALTER TABLE devices ADD COLUMN left_controller_battery_percent INTEGER"
            ))
        if "right_controller_battery_percent" not in columns:
            connection.execute(text(
                "ALTER TABLE devices ADD COLUMN right_controller_battery_percent INTEGER"
            ))
        if "is_charging" not in columns:
            connection.execute(text(
                "ALTER TABLE devices ADD COLUMN is_charging BOOLEAN"
            ))
        if "installed_apps" not in columns:
            connection.execute(text("ALTER TABLE devices ADD COLUMN installed_apps JSON"))
        if "current_app_package" not in columns:
            connection.execute(text("ALTER TABLE devices ADD COLUMN current_app_package VARCHAR(300)"))
        connection.execute(text("UPDATE devices SET installed_apps = '[]' WHERE installed_apps IS NULL"))


ensure_device_status_columns()


def ensure_user_columns() -> None:
    columns = {column["name"] for column in inspect(engine).get_columns("users")}
    with engine.begin() as connection:
        if "is_initial_admin" not in columns:
            connection.execute(text(
                "ALTER TABLE users ADD COLUMN is_initial_admin BOOLEAN NOT NULL DEFAULT FALSE"
            ))
            connection.execute(text(
                "UPDATE users SET is_initial_admin = TRUE "
                "WHERE id = (SELECT id FROM users WHERE role = 'admin' ORDER BY created_at, id LIMIT 1)"
            ))
        if "auth_source" not in columns:
            connection.execute(text(
                "ALTER TABLE users ADD COLUMN auth_source VARCHAR(20) NOT NULL DEFAULT 'local'"
            ))


ensure_user_columns()


def ensure_directory_auth_columns() -> None:
    columns = {column["name"] for column in inspect(engine).get_columns("directory_auth_config")}
    if "ignore_tls_errors" not in columns or "admin_group_dn" not in columns:
        with engine.begin() as connection:
            if "ignore_tls_errors" not in columns:
                connection.execute(text(
                    "ALTER TABLE directory_auth_config "
                    "ADD COLUMN ignore_tls_errors BOOLEAN NOT NULL DEFAULT FALSE"
                ))
            if "admin_group_dn" not in columns:
                connection.execute(text(
                    "ALTER TABLE directory_auth_config "
                    "ADD COLUMN admin_group_dn VARCHAR(500) NOT NULL DEFAULT ''"
                ))


ensure_directory_auth_columns()


def ensure_pairing_public_key_column() -> None:
    columns = {column["name"] for column in inspect(engine).get_columns("pairing_requests")}
    if "device_public_key" not in columns:
        with engine.begin() as connection:
            connection.execute(text("ALTER TABLE pairing_requests ADD COLUMN device_public_key TEXT"))


ensure_pairing_public_key_column()

DEVICE_OFFLINE_AFTER = timedelta(seconds=30)

app = FastAPI(title="Orbit Quest Management API", version="0.1.0")
logger = logging.getLogger("orbit.updates")
update_stop_event = threading.Event()
UPDATE_VERSION_PATTERN = re.compile(r"^\d+(?:\.\d+){1,3}$")
UPDATE_CHECKSUM_PATTERN = re.compile(r"^[0-9a-fA-F]{64}$")
app.add_middleware(
    CORSMiddleware,
    allow_origins=settings.cors_origin_list,
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


def update_apk_path(checksum: str | None) -> Path | None:
    if not checksum or UPDATE_CHECKSUM_PATTERN.fullmatch(checksum) is None:
        return None
    return Path(settings.update_storage_dir) / f"{checksum.lower()}.apk"


def is_newer_version(candidate: str, current: str) -> bool:
    if UPDATE_VERSION_PATTERN.fullmatch(candidate) is None or UPDATE_VERSION_PATTERN.fullmatch(current) is None:
        return False
    candidate_parts = tuple(int(part) for part in candidate.split("."))
    current_parts = tuple(int(part) for part in current.split("."))
    padded_length = max(len(candidate_parts), len(current_parts))
    return candidate_parts + (0,) * (padded_length - len(candidate_parts)) > current_parts + (0,) * (padded_length - len(current_parts))


def download_update_asset(download_url: str, checksum: str, expected_size: int | None) -> Path:
    destination = update_apk_path(checksum)
    if destination is None:
        raise ValueError("APK nemá platný SHA-256 digest.")
    destination.parent.mkdir(parents=True, exist_ok=True)
    request = urllib.request.Request(
        download_url,
        headers={
            "Accept": "application/octet-stream",
            "User-Agent": "Orbit-Quest-Management",
        },
    )
    temporary_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            dir=destination.parent,
            prefix=".orbit-update-",
            suffix=".part",
            delete=False,
        ) as temporary_file:
            temporary_path = Path(temporary_file.name)
            digest = hashlib.sha256()
            downloaded_size = 0
            with urllib.request.urlopen(request, timeout=60) as response:
                while True:
                    chunk = response.read(64 * 1024)
                    if not chunk:
                        break
                    temporary_file.write(chunk)
                    digest.update(chunk)
                    downloaded_size += len(chunk)
            if expected_size is not None and downloaded_size != expected_size:
                raise ValueError("Velikost staženého APK neodpovídá GitHub Release.")
            if digest.hexdigest() != checksum.lower():
                raise ValueError("SHA-256 staženého APK neodpovídá GitHub Release.")
        os.replace(temporary_path, destination)
        return destination
    finally:
        if temporary_path is not None:
            temporary_path.unlink(missing_ok=True)


def refresh_github_update() -> None:
    api_url = f"https://api.github.com/repos/{settings.github_repository}/releases/latest"
    request = urllib.request.Request(
        api_url,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": "Orbit-Quest-Management",
        },
    )
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            release = json.load(response)
    except (OSError, urllib.error.URLError, json.JSONDecodeError) as error:
        logger.warning("GitHub release se nepodařilo načíst: %s", error)
        return

    if not isinstance(release, dict):
        logger.warning("Odpověď GitHub Releases nemá očekávaný formát.")
        return
    assets = release.get("assets", [])
    apk_asset = next(
        (asset for asset in assets if str(asset.get("name", "")).lower().endswith(".apk")),
        None,
    )
    if apk_asset is None:
        logger.warning("GitHub release %s neobsahuje APK asset.", release.get("tag_name", "unknown"))
        return
    version = str(release.get("tag_name", "")).removeprefix("v").strip()
    download_url = apk_asset.get("browser_download_url")
    parsed_download_url = urlparse(download_url or "")
    if (
        UPDATE_VERSION_PATTERN.fullmatch(version) is None
        or parsed_download_url.scheme != "https"
        or parsed_download_url.hostname != "github.com"
    ):
        logger.warning("GitHub release nemá platnou verzi nebo URL APK.")
        return

    checksum = apk_asset.get("digest")
    if isinstance(checksum, str) and checksum.startswith("sha256:"):
        checksum = checksum.removeprefix("sha256:")
    if not isinstance(checksum, str) or UPDATE_CHECKSUM_PATTERN.fullmatch(checksum) is None:
        logger.warning("APK asset release %s nemá SHA-256 digest.", version)
        return
    expected_size = apk_asset.get("size")
    if not isinstance(expected_size, int) or expected_size <= 0:
        expected_size = None

    with SessionLocal() as db:
        package = db.scalar(select(UpdatePackage).where(UpdatePackage.version == version))
        existing_path = update_apk_path(checksum)
        if package is not None and package.checksum == checksum and existing_path is not None and existing_path.is_file():
            return

    try:
        download_update_asset(download_url, checksum, expected_size)
    except (OSError, urllib.error.URLError, ValueError) as error:
        logger.warning("APK release %s se nepodařilo stáhnout a ověřit: %s", version, error)
        return

    with SessionLocal() as db:
        package = db.scalar(select(UpdatePackage).where(UpdatePackage.version == version))
        backend_download_url = f"/api/updates/{quote(version, safe='')}/download"
        if package is None:
            package = UpdatePackage(version=version, download_url=backend_download_url, checksum=checksum)
            db.add(package)
        else:
            package.download_url = backend_download_url
            package.checksum = checksum
        db.commit()


def github_update_loop() -> None:
    while not update_stop_event.is_set():
        refresh_github_update()
        update_stop_event.wait(max(60, settings.github_update_interval_seconds))


@app.on_event("startup")
def start_github_update_loop() -> None:
    threading.Thread(target=github_update_loop, name="github-update-checker", daemon=True).start()


@app.on_event("shutdown")
def stop_github_update_loop() -> None:
    update_stop_event.set()

webrtc_connections: dict[str, set[WebSocket]] = {}
SESSION_COOKIE = "orbit_session"
SESSION_DURATION = timedelta(hours=8)
PUBLIC_API_PATHS = {
    "/api/health", "/api/auth/status", "/api/auth/login", "/api/auth/setup",
    "/api/devices/heartbeat", "/api/pairing/discover", "/api/webrtc/config",
}


def _encoded(value: bytes) -> str:
    return base64.urlsafe_b64encode(value).decode("ascii").rstrip("=")


def _decoded(value: str) -> bytes:
    return base64.urlsafe_b64decode(value + "=" * (-len(value) % 4))


def password_digest(password: str, salt: bytes | None = None) -> str:
    salt = salt or secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, 310_000)
    return f"pbkdf2_sha256$310000${_encoded(salt)}${_encoded(digest)}"


def password_matches(password: str, stored_digest: str) -> bool:
    try:
        algorithm, rounds, salt, digest = stored_digest.split("$")
        if algorithm != "pbkdf2_sha256":
            return False
        calculated = hashlib.pbkdf2_hmac(
            "sha256", password.encode("utf-8"), _decoded(salt), int(rounds)
        )
        return hmac.compare_digest(_encoded(calculated), digest)
    except (ValueError, TypeError):
        return False


def directory_config_encryption_key() -> bytes:
    key_material = hashlib.sha256(
        f"orbit-directory-config:{settings.auth_secret}".encode("utf-8")
    ).digest()
    return base64.urlsafe_b64encode(key_material)


def encrypt_directory_password(password: str) -> str:
    return Fernet(directory_config_encryption_key()).encrypt(password.encode("utf-8")).decode("ascii")


def decrypt_directory_password(config: DirectoryAuthConfig) -> str:
    if not config.bind_password_encrypted:
        return ""
    try:
        return Fernet(directory_config_encryption_key()).decrypt(
            config.bind_password_encrypted.encode("ascii")
        ).decode("utf-8")
    except InvalidToken as error:
        raise RuntimeError("Heslo LDAP nelze dešifrovat; ověřte nastavení AUTH_SECRET.") from error


def security_pin_encryption_key() -> bytes:
    key_material = hashlib.sha256(
        f"orbit-security-pin:{settings.auth_secret}".encode("utf-8")
    ).digest()
    return base64.urlsafe_b64encode(key_material)


def encrypt_security_pin(pin: str) -> str:
    return Fernet(security_pin_encryption_key()).encrypt(pin.encode("utf-8")).decode("ascii")


def decrypt_security_pin(config: SecurityPinConfig) -> str:
    try:
        return Fernet(security_pin_encryption_key()).decrypt(
            config.pin_encrypted.encode("ascii")
        ).decode("utf-8")
    except InvalidToken as error:
        raise RuntimeError("Bezpečnostní PIN nelze dešifrovat; ověřte nastavení AUTH_SECRET.") from error


def load_device_public_key(encoded_key: str) -> rsa.RSAPublicKey:
    try:
        key_bytes = base64.b64decode(encoded_key, validate=True)
        public_key = serialization.load_der_public_key(key_bytes)
    except (ValueError, TypeError) as error:
        raise HTTPException(status_code=400, detail="Veřejný klíč headsetu není platný.") from error
    if not isinstance(public_key, rsa.RSAPublicKey) or public_key.key_size < 2048:
        raise HTTPException(status_code=400, detail="Headset musí poslat RSA veřejný klíč o délce alespoň 2048 bitů.")
    return public_key


def encrypt_pin_for_device(pin: str, encoded_key: str) -> str:
    encrypted_pin = load_device_public_key(encoded_key).encrypt(
        pin.encode("utf-8"),
        padding.OAEP(
            # Quest 2's Android Keystore fails OAEP with MGF1-SHA256.
            mgf=padding.MGF1(algorithm=hashes.SHA1()),
            algorithm=hashes.SHA256(),
            label=None,
        ),
    )
    return base64.b64encode(encrypted_pin).decode("ascii")


def create_device_deregistration_challenge(device_id: str, serial_number: str) -> tuple[str, str]:
    nonce = secrets.token_urlsafe(32)
    payload = {
        "device_id": device_id,
        "serial_number": serial_number,
        "nonce": nonce,
        "expires_at": int((utc_now() + timedelta(minutes=2)).timestamp()),
    }
    encoded_payload = _encoded(json.dumps(payload, separators=(",", ":")).encode("utf-8"))
    signature = hmac.new(
        settings.auth_secret.encode("utf-8"),
        encoded_payload.encode("ascii"),
        hashlib.sha256,
    ).digest()
    return f"{encoded_payload}.{_encoded(signature)}", nonce


def decode_device_deregistration_challenge(token: str) -> dict:
    try:
        encoded_payload, encoded_signature = token.split(".", 1)
        expected = hmac.new(
            settings.auth_secret.encode("utf-8"),
            encoded_payload.encode("ascii"),
            hashlib.sha256,
        ).digest()
        if not hmac.compare_digest(_decoded(encoded_signature), expected):
            raise ValueError("Invalid challenge signature.")
        payload = json.loads(_decoded(encoded_payload))
        if payload.get("expires_at", 0) < int(utc_now().timestamp()):
            raise ValueError("Expired challenge.")
        return payload
    except (ValueError, TypeError, UnicodeDecodeError, json.JSONDecodeError):
        raise HTTPException(status_code=403, detail="Ověření odebrání zařízení vypršelo nebo není platné.") from None


def read_directory_config(config: DirectoryAuthConfig | None) -> DirectoryAuthConfigRead:
    if config is None:
        return DirectoryAuthConfigRead(
            enabled=False,
            server_url="",
            base_dn="",
            user_filter="(sAMAccountName={username})",
            username_attribute="sAMAccountName",
            bind_dn="",
            bind_password_configured=False,
            ignore_tls_errors=False,
            admin_group_dn="",
        )
    return DirectoryAuthConfigRead(
        enabled=config.enabled,
        server_url=config.server_url,
        base_dn=config.base_dn,
        user_filter=config.user_filter,
        username_attribute=config.username_attribute,
        bind_dn=config.bind_dn,
        bind_password_configured=bool(config.bind_password_encrypted),
        ignore_tls_errors=bool(config.ignore_tls_errors),
        admin_group_dn=config.admin_group_dn or "",
    )


def authenticate_ldap(
    config: DirectoryAuthConfig,
    username: str,
    password: str,
) -> DirectoryIdentity | None:
    try:
        return authenticate_directory_user(
            config,
            username,
            password,
            decrypt_directory_password(config),
        )
    except DirectoryUnavailable as error:
        logger = logging.getLogger("orbit.auth")
        logger.error("LDAP přihlášení selhalo kvůli nedostupnosti adresáře: %s", error)
        raise HTTPException(status_code=503, detail="Adresářová služba není dostupná.") from error


def create_session(user: User) -> str:
    payload = {
        "user_id": user.id,
        "role": user.role.value if isinstance(user.role, UserRole) else user.role,
        "expires_at": int((utc_now() + SESSION_DURATION).timestamp()),
    }
    encoded_payload = _encoded(json.dumps(payload, separators=(",", ":")).encode("utf-8"))
    signature = hmac.new(settings.auth_secret.encode("utf-8"), encoded_payload.encode("ascii"), hashlib.sha256).digest()
    return f"{encoded_payload}.{_encoded(signature)}"


def decode_session(token: str | None) -> dict | None:
    if not token or "." not in token:
        return None
    encoded_payload, encoded_signature = token.split(".", 1)
    expected = hmac.new(
        settings.auth_secret.encode("utf-8"), encoded_payload.encode("ascii"), hashlib.sha256
    ).digest()
    try:
        if not hmac.compare_digest(_decoded(encoded_signature), expected):
            return None
        payload = json.loads(_decoded(encoded_payload))
    except (ValueError, UnicodeDecodeError, json.JSONDecodeError):
        return None
    if payload.get("expires_at", 0) < int(utc_now().timestamp()):
        return None
    return payload


def find_session_user(request: Request, db: Session) -> User | None:
    session = decode_session(request.cookies.get(SESSION_COOKIE))
    if session is None:
        return None
    return db.get(User, session.get("user_id"))


@app.middleware("http")
async def require_authentication(request: Request, call_next):
    path = request.url.path
    public_pairing_status = (
        request.method == "GET"
        and path.startswith("/api/pairing/")
        and (path.count("/") == 3 or path.endswith("/security-pin") and path.count("/") == 4)
    )
    path_parts = path.strip("/").split("/")
    public_agent_command = (
        (
            request.method == "GET"
            and len(path_parts) == 4
            and path_parts[0:2] == ["api", "devices"]
            and path_parts[3] == "commands"
        )
        or (
            request.method == "PATCH"
            and len(path_parts) == 5
            and path_parts[0:2] == ["api", "devices"]
            and path_parts[3] == "commands"
        )
    )
    public_agent_deregistration = (
        len(path_parts) == 4
        and path_parts[0:2] == ["api", "devices"]
        and (
            request.method == "POST" and path_parts[3] == "deregister"
            or request.method == "GET" and path_parts[3] == "deregistration-challenge"
        )
    )
    public_agent_update_download = (
        request.method == "GET"
        and len(path_parts) == 4
        and path_parts[:2] == ["api", "updates"]
        and path_parts[3] == "download"
    )
    if (
        request.method == "OPTIONS"
        or not path.startswith("/api/")
        or path in PUBLIC_API_PATHS
        or public_pairing_status
        or public_agent_command
        or public_agent_deregistration
        or public_agent_update_download
    ):
        return await call_next(request)
    with SessionLocal() as db:
        user = find_session_user(request, db)
    if user is None:
        return Response(content='{"detail":"Přihlášení je vyžadováno."}', status_code=401, media_type="application/json")
    request.state.user = user
    return await call_next(request)


def current_user(request: Request) -> User:
    user = getattr(request.state, "user", None)
    if user is None:
        raise HTTPException(status_code=401, detail="Přihlášení je vyžadováno.")
    return user


def admin_user(request: Request) -> User:
    user = current_user(request)
    if user.role != UserRole.admin:
        raise HTTPException(status_code=403, detail="Tato akce vyžaduje roli admin.")
    return user


def set_session_cookie(response: Response, user: User) -> None:
    response.set_cookie(
        SESSION_COOKIE,
        create_session(user),
        max_age=int(SESSION_DURATION.total_seconds()),
        httponly=True,
        secure=settings.auth_cookie_secure,
        samesite="lax",
    )


@app.get("/api/auth/status", response_model=AuthStatus, tags=["auth"])
def auth_status(request: Request, db: Session = Depends(get_db)) -> AuthStatus:
    user = find_session_user(request, db)
    if user is not None:
        return AuthStatus(setup_required=False, user=user)
    return AuthStatus(setup_required=db.scalar(select(User).limit(1)) is None)


@app.get("/api/auth/directory", response_model=DirectoryAuthConfigRead, tags=["auth"])
def get_directory_auth_config(request: Request, db: Session = Depends(get_db)) -> DirectoryAuthConfigRead:
    admin_user(request)
    return read_directory_config(db.get(DirectoryAuthConfig, "default"))


@app.put("/api/auth/directory", response_model=DirectoryAuthConfigRead, tags=["auth"])
def update_directory_auth_config(
    data: DirectoryAuthConfigUpdate,
    request: Request,
    db: Session = Depends(get_db),
) -> DirectoryAuthConfigRead:
    admin_user(request)
    server_url = data.server_url.strip()
    parsed_url = urlparse(server_url)
    if server_url and (
        parsed_url.scheme not in {"ldap", "ldaps"}
        or not parsed_url.hostname
        or parsed_url.username is not None
        or parsed_url.password is not None
        or parsed_url.path not in {"", "/"}
        or parsed_url.query
        or parsed_url.fragment
    ):
        raise HTTPException(status_code=400, detail="Zadejte platnou URL LDAP serveru (ldap:// nebo ldaps://).")
    try:
        server_port = parsed_url.port
    except ValueError as error:
        raise HTTPException(status_code=400, detail="Port LDAP serveru není platný.") from error
    if server_port is not None and not 1 <= server_port <= 65535:
        raise HTTPException(status_code=400, detail="Port LDAP serveru není platný.")
    if data.enabled and (not server_url or not data.base_dn.strip()):
        raise HTTPException(status_code=400, detail="Pro zapnutí LDAP zadejte URL serveru a Base DN.")
    if data.enabled and data.user_filter.count("{username}") != 1:
        raise HTTPException(
            status_code=400,
            detail="LDAP filtr musí obsahovat právě jeden zástupný text {username}.",
        )
    if not data.username_attribute.replace("-", "").isalnum() or not data.username_attribute[0].isalpha():
        raise HTTPException(status_code=400, detail="LDAP atribut uživatelského jména není platný.")

    config = db.get(DirectoryAuthConfig, "default")
    if config is None:
        config = DirectoryAuthConfig(id="default")
        db.add(config)
    existing_password = config.bind_password_encrypted
    if data.clear_bind_password and data.bind_password:
        raise HTTPException(status_code=400, detail="Nelze současně nastavit i vymazat heslo LDAP.")
    if data.bind_password and not data.bind_dn.strip():
        raise HTTPException(status_code=400, detail="Pro heslo bind účtu LDAP zadejte také jeho DN.")
    if data.bind_dn.strip() and (
        data.clear_bind_password or (not data.bind_password and not existing_password)
    ):
        raise HTTPException(status_code=400, detail="Pro bind účet LDAP zadejte také jeho heslo.")

    config.enabled = data.enabled
    config.server_url = server_url
    config.base_dn = data.base_dn.strip()
    config.user_filter = data.user_filter.strip()
    config.username_attribute = data.username_attribute.strip()
    config.bind_dn = data.bind_dn.strip()
    config.ignore_tls_errors = data.ignore_tls_errors
    config.admin_group_dn = data.admin_group_dn.strip()
    if data.clear_bind_password:
        config.bind_password_encrypted = ""
    elif data.bind_password:
        config.bind_password_encrypted = encrypt_directory_password(data.bind_password)
    try:
        db.commit()
    except SQLAlchemyError:
        db.rollback()
        raise
    db.refresh(config)
    return read_directory_config(config)


@app.post(
    "/api/auth/directory/test",
    response_model=DirectoryAuthTestResult,
    tags=["auth"],
)
def test_directory_auth_config(
    request: Request,
    db: Session = Depends(get_db),
) -> DirectoryAuthTestResult:
    admin_user(request)
    config = db.get(DirectoryAuthConfig, "default")
    if config is None or not config.server_url or not config.base_dn:
        raise HTTPException(status_code=400, detail="Nejprve uložte URL LDAP serveru a Base DN.")
    try:
        test_directory_connection(config, decrypt_directory_password(config))
    except DirectoryUnavailable as error:
        raise HTTPException(status_code=502, detail=str(error)) from error
    return DirectoryAuthTestResult(success=True, message="Spojení, TLS a bind účtu LDAP jsou v pořádku.")


@app.get("/api/security-pin", response_model=SecurityPinRead, tags=["security"])
def get_security_pin(request: Request, db: Session = Depends(get_db)) -> SecurityPinRead:
    admin_user(request)
    return SecurityPinRead(configured=db.get(SecurityPinConfig, "default") is not None)


@app.put("/api/security-pin", response_model=SecurityPinRead, tags=["security"])
def update_security_pin(
    data: SecurityPinUpdate,
    request: Request,
    db: Session = Depends(get_db),
) -> SecurityPinRead:
    admin_user(request)
    config = db.get(SecurityPinConfig, "default")
    if config is None:
        config = SecurityPinConfig(id="default", pin_encrypted=encrypt_security_pin(data.pin))
        db.add(config)
    else:
        config.pin_encrypted = encrypt_security_pin(data.pin)
    db.commit()
    return SecurityPinRead(configured=True)


@app.post("/api/auth/setup", response_model=UserRead, status_code=status.HTTP_201_CREATED, tags=["auth"])
def setup_admin(data: SetupCreate, response: Response, db: Session = Depends(get_db)) -> User:
    if db.scalar(select(User).limit(1)) is not None:
        raise HTTPException(status_code=409, detail="Počáteční admin už byl vytvořen.")
    user = User(
        username=data.username,
        password_hash=password_digest(data.password),
        role=UserRole.admin,
        is_initial_admin=True,
    )
    db.add(user)
    try:
        db.commit()
    except IntegrityError as error:
        db.rollback()
        raise HTTPException(status_code=409, detail="Uživatelské jméno již existuje.") from error
    db.refresh(user)
    set_session_cookie(response, user)
    return user


@app.post("/api/auth/login", response_model=UserRead, tags=["auth"])
def login(data: LoginCreate, response: Response, db: Session = Depends(get_db)) -> User:
    user = db.scalar(select(User).where(User.username == data.username))
    if user is not None and user.auth_source == "local":
        if not password_matches(data.password, user.password_hash):
            raise HTTPException(status_code=401, detail="Uživatelské jméno nebo heslo není správné.")
    else:
        config = db.get(DirectoryAuthConfig, "default")
        if config is None or not config.enabled:
            raise HTTPException(status_code=401, detail="Uživatelské jméno nebo heslo není správné.")
        directory_identity = authenticate_ldap(config, data.username, data.password)
        if (
            directory_identity is None
            or not directory_identity.username
            or len(directory_identity.username) > 120
        ):
            raise HTTPException(status_code=401, detail="Uživatelské jméno nebo heslo není správné.")
        directory_username = directory_identity.username
        user = db.scalar(select(User).where(User.username == directory_username))
        if user is not None and user.auth_source != "ldap":
            raise HTTPException(status_code=401, detail="Uživatelské jméno nebo heslo není správné.")
        if user is None:
            user = User(
                username=directory_username,
                password_hash=password_digest(secrets.token_urlsafe(32)),
                auth_source="ldap",
                role=(
                    UserRole.admin
                    if directory_identity.is_admin
                    else UserRole.user
                ),
            )
            db.add(user)
            try:
                db.commit()
            except IntegrityError:
                db.rollback()
                user = db.scalar(select(User).where(User.username == directory_username))
                if user is None or user.auth_source != "ldap":
                    raise HTTPException(
                        status_code=401,
                        detail="Uživatelské jméno nebo heslo není správné.",
                    )
            else:
                db.refresh(user)
        if directory_identity.is_admin is not None:
            directory_role = (
                UserRole.admin if directory_identity.is_admin else UserRole.user
            )
            if user.role != directory_role:
                user.role = directory_role
                db.commit()
                db.refresh(user)
    set_session_cookie(response, user)
    return user


@app.post("/api/auth/logout", status_code=status.HTTP_204_NO_CONTENT, tags=["auth"])
def logout(response: Response) -> None:
    response.delete_cookie(SESSION_COOKIE)


@app.post("/api/auth/password", response_model=UserRead, tags=["auth"])
def change_password(data: PasswordChange, request: Request, response: Response, db: Session = Depends(get_db)) -> User:
    user = current_user(request)
    if user.auth_source != "local":
        raise HTTPException(status_code=400, detail="Heslo spravuje vaše adresářová služba.")
    if not password_matches(data.current_password, user.password_hash):
        raise HTTPException(status_code=400, detail="Současné heslo není správné.")
    user.password_hash = password_digest(data.new_password)
    db.commit()
    db.refresh(user)
    set_session_cookie(response, user)
    return user


@app.get("/api/users", response_model=list[UserRead], tags=["users"])
def list_users(request: Request, db: Session = Depends(get_db)) -> list[User]:
    admin_user(request)
    return list(db.scalars(select(User).order_by(User.username)))


@app.post("/api/users", response_model=UserRead, status_code=status.HTTP_201_CREATED, tags=["users"])
def create_user(data: UserCreate, request: Request, db: Session = Depends(get_db)) -> User:
    admin_user(request)
    user = User(username=data.username, password_hash=password_digest(data.password), role=data.role)
    db.add(user)
    try:
        db.commit()
    except IntegrityError as error:
        db.rollback()
        raise HTTPException(status_code=409, detail="Uživatelské jméno již existuje.") from error
    db.refresh(user)
    return user


@app.patch("/api/users/{user_id}", response_model=UserRead, tags=["users"])
def update_user_role(
    user_id: str,
    data: UserRoleUpdate,
    request: Request,
    db: Session = Depends(get_db),
) -> User:
    admin_user(request)
    user = db.get(User, user_id)
    if user is None:
        raise HTTPException(status_code=404, detail="Uživatel nebyl nalezen.")
    if user.is_initial_admin and data.role != UserRole.admin:
        raise HTTPException(status_code=400, detail="Roli základního admina nelze odebrat.")
    user.role = data.role
    db.commit()
    db.refresh(user)
    return user


@app.delete("/api/users/{user_id}", status_code=status.HTTP_204_NO_CONTENT, tags=["users"])
def delete_user(user_id: str, request: Request, db: Session = Depends(get_db)) -> None:
    user = admin_user(request)
    target = db.get(User, user_id)
    if target is None:
        raise HTTPException(status_code=404, detail="Uživatel nebyl nalezen.")
    if target.is_initial_admin:
        raise HTTPException(status_code=400, detail="Základního admina nelze odstranit.")
    if user.id == user_id:
        raise HTTPException(status_code=400, detail="Vlastní účet nelze odstranit.")
    db.delete(target)
    db.commit()


@app.websocket("/api/webrtc/{device_id}")
async def webrtc_signaling(device_id: str, websocket: WebSocket) -> None:
    await websocket.accept()
    connections = webrtc_connections.setdefault(device_id, set())
    connections.add(websocket)
    try:
        while True:
            message = await websocket.receive_text()
            for peer in tuple(connections):
                if peer is not websocket:
                    try:
                        await peer.send_text(message)
                    except (RuntimeError, WebSocketDisconnect):
                        connections.discard(peer)
    except WebSocketDisconnect:
        connections.discard(websocket)
    finally:
        if not connections:
            webrtc_connections.pop(device_id, None)


@app.get("/api/webrtc/config", tags=["webrtc"])
def webrtc_config() -> dict[str, list[dict]]:
    return {"ice_servers": settings.webrtc_ice_server_list}


@app.get("/api/health", response_model=HealthRead, tags=["system"])
def health(db: Session = Depends(get_db)) -> HealthRead:
    try:
        db.execute(text("SELECT 1"))
    except Exception as error:
        raise HTTPException(status_code=503, detail="Databáze není dostupná.") from error
    return HealthRead(status="ok", database="ok")


@app.get("/api/devices", response_model=list[DeviceRead], tags=["devices"])
def list_devices(db: Session = Depends(get_db)) -> list[Device]:
    now = utc_now()
    devices = list(db.scalars(select(Device).order_by(Device.created_at.desc())))
    changed = False
    for device in devices:
        if device.last_seen_at is not None and as_utc(device.last_seen_at) + DEVICE_OFFLINE_AFTER < now:
            if device.status != DeviceStatus.offline:
                device.status = DeviceStatus.offline
                changed = True
    if changed:
        db.commit()
    return devices


def device_group_read(group: DeviceGroup) -> DeviceGroupRead:
    return DeviceGroupRead(
        id=group.id,
        name=group.name,
        device_ids=[device.id for device in group.devices],
        created_at=group.created_at,
    )


@app.get("/api/groups", response_model=list[DeviceGroupRead], tags=["groups"])
def list_device_groups(db: Session = Depends(get_db)) -> list[DeviceGroupRead]:
    groups = list(db.scalars(select(DeviceGroup).order_by(DeviceGroup.created_at.desc())))
    return [device_group_read(group) for group in groups]


@app.post("/api/groups", response_model=DeviceGroupRead, status_code=status.HTTP_201_CREATED, tags=["groups"])
def create_device_group(data: DeviceGroupCreate, request: Request, db: Session = Depends(get_db)) -> DeviceGroupRead:
    admin_user(request)
    if db.scalar(select(DeviceGroup).where(DeviceGroup.name == data.name)) is not None:
        raise HTTPException(status_code=409, detail="Skupina s tímto názvem již existuje.")
    devices = [db.get(Device, device_id) for device_id in dict.fromkeys(data.device_ids)]
    if any(device is None for device in devices):
        raise HTTPException(status_code=404, detail="Jedno z vybraných zařízení nebylo nalezeno.")
    group = DeviceGroup(name=data.name, devices=[device for device in devices if device is not None])
    db.add(group)
    db.commit()
    db.refresh(group)
    return device_group_read(group)


@app.put("/api/groups/{group_id}", response_model=DeviceGroupRead, tags=["groups"])
def update_device_group(group_id: str, data: DeviceGroupCreate, request: Request, db: Session = Depends(get_db)) -> DeviceGroupRead:
    admin_user(request)
    group = db.get(DeviceGroup, group_id)
    if group is None:
        raise HTTPException(status_code=404, detail="Skupina nebyla nalezena.")
    existing = db.scalar(select(DeviceGroup).where(DeviceGroup.name == data.name, DeviceGroup.id != group_id))
    if existing is not None:
        raise HTTPException(status_code=409, detail="Skupina s tímto názvem již existuje.")
    devices = [db.get(Device, device_id) for device_id in dict.fromkeys(data.device_ids)]
    if any(device is None for device in devices):
        raise HTTPException(status_code=404, detail="Jedno z vybraných zařízení nebylo nalezeno.")
    group.name = data.name
    group.devices = [device for device in devices if device is not None]
    db.commit()
    db.refresh(group)
    return device_group_read(group)


@app.delete("/api/groups/{group_id}", status_code=status.HTTP_204_NO_CONTENT, tags=["groups"])
def delete_device_group(group_id: str, request: Request, db: Session = Depends(get_db)) -> None:
    admin_user(request)
    group = db.get(DeviceGroup, group_id)
    if group is None:
        raise HTTPException(status_code=404, detail="Skupina nebyla nalezena.")
    db.delete(group)
    db.commit()


@app.get("/api/updates/latest", response_model=UpdatePackageRead | None, tags=["updates"])
def latest_update(db: Session = Depends(get_db)):
    package = db.scalar(select(UpdatePackage).order_by(desc(UpdatePackage.created_at)).limit(1))
    apk_path = update_apk_path(package.checksum) if package is not None else None
    if package is None or apk_path is None or not apk_path.is_file():
        return None
    return package


@app.get("/api/updates/{version}/download", tags=["updates"])
def download_update(version: str, db: Session = Depends(get_db)) -> FileResponse:
    package = db.scalar(select(UpdatePackage).where(UpdatePackage.version == version))
    apk_path = update_apk_path(package.checksum) if package is not None else None
    if package is None or apk_path is None or not apk_path.is_file():
        raise HTTPException(status_code=404, detail="Balíček aktualizace nebyl nalezen.")
    return FileResponse(
        apk_path,
        media_type="application/vnd.android.package-archive",
        filename=f"orbit-agent-{version}.apk",
    )


def pin_digest(nonce: str, pin: str) -> str:
    return hashlib.sha256(f"{nonce}:{pin}".encode("utf-8")).hexdigest()


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def as_utc(value: datetime) -> datetime:
    if value.tzinfo is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def expire_pairing_requests(db: Session) -> None:
    now = utc_now()
    requests = db.scalars(
        select(PairingRequest).where(
            PairingRequest.status == PairingStatus.pending,
        )
    )
    for pairing in requests:
        if as_utc(pairing.expires_at) < now:
            pairing.status = PairingStatus.expired


@app.get("/api/pairing", response_model=list[PairingRead], tags=["pairing"])
def list_pairing_requests(db: Session = Depends(get_db)) -> list[PairingRequest]:
    expire_pairing_requests(db)
    db.commit()
    return list(db.scalars(
        select(PairingRequest)
        .where(PairingRequest.status == PairingStatus.pending)
        .order_by(PairingRequest.created_at.desc())
    ))


@app.post("/api/pairing/discover", response_model=PairingRead, status_code=status.HTTP_201_CREATED, tags=["pairing"])
def discover_device(data: PairingDiscovery, db: Session = Depends(get_db)) -> PairingRequest:
    if data.pin is None and data.pin_digest is None:
        raise HTTPException(status_code=400, detail="Discovery musí obsahovat PIN důkaz.")
    if data.device_public_key is not None:
        load_device_public_key(data.device_public_key)
    digest = data.pin_digest or pin_digest(data.nonce, data.pin or "")
    pairing = PairingRequest(
        name=data.name,
        serial_number=data.serial_number,
        model=data.model,
        nonce=data.nonce,
        pin_digest=digest,
        device_public_key=data.device_public_key,
        expires_at=utc_now() + timedelta(minutes=5),
    )
    db.add(pairing)
    db.add(AuditEvent(type=EventType.pairing_discovered, message=f"Objeveno zařízení {data.name}."))
    db.commit()
    db.refresh(pairing)
    return pairing


@app.get(
    "/api/pairing/{pairing_id}/security-pin",
    response_model=PairingSecurityPinRead,
    tags=["pairing"],
)
def get_pairing_security_pin(pairing_id: str, db: Session = Depends(get_db)) -> PairingSecurityPinRead:
    pairing = db.get(PairingRequest, pairing_id)
    if pairing is None:
        raise HTTPException(status_code=404, detail="Pairing žádost nebyla nalezena.")
    if pairing.status != PairingStatus.confirmed:
        raise HTTPException(status_code=409, detail="Bezpečnostní PIN lze stáhnout až po potvrzení párování.")
    if pairing.device_id is None or db.get(Device, pairing.device_id) is None:
        raise HTTPException(status_code=409, detail="Headset již není registrovaný.")
    if not pairing.device_public_key:
        raise HTTPException(status_code=409, detail="Párovací žádost neobsahuje šifrovací klíč headsetu.")
    config = db.get(SecurityPinConfig, "default")
    if config is None:
        raise HTTPException(status_code=409, detail="Administrátor ještě nenastavil bezpečnostní PIN.")
    return PairingSecurityPinRead(
        encrypted_pin=encrypt_pin_for_device(decrypt_security_pin(config), pairing.device_public_key)
    )


@app.get("/api/pairing/{pairing_id}", response_model=PairingRead, tags=["pairing"])
def get_pairing(pairing_id: str, db: Session = Depends(get_db)) -> PairingRequest:
    pairing = db.get(PairingRequest, pairing_id)
    if pairing is None:
        raise HTTPException(status_code=404, detail="Pairing žádost nebyla nalezena.")
    if pairing.status == PairingStatus.pending and as_utc(pairing.expires_at) < utc_now():
        pairing.status = PairingStatus.expired
        db.commit()
        db.refresh(pairing)
    return pairing


@app.post("/api/pairing/{pairing_id}/confirm", response_model=DeviceRead, tags=["pairing"])
def confirm_pairing(pairing_id: str, data: PairingConfirm, request: Request, db: Session = Depends(get_db)) -> Device:
    admin_user(request)
    pairing = db.get(PairingRequest, pairing_id)
    if pairing is None:
        raise HTTPException(status_code=404, detail="Pairing žádost nebyla nalezena.")
    if pairing.status != PairingStatus.pending:
        raise HTTPException(status_code=409, detail="Pairing žádost již není aktivní.")
    if as_utc(pairing.expires_at) < utc_now():
        pairing.status = PairingStatus.expired
        db.commit()
        raise HTTPException(status_code=410, detail="Pairing žádost vypršela.")
    if pin_digest(pairing.nonce, data.pin) != pairing.pin_digest:
        raise HTTPException(status_code=400, detail="PIN není správný.")
    if db.get(SecurityPinConfig, "default") is None:
        raise HTTPException(status_code=409, detail="Před párováním nastavte bezpečnostní PIN v administraci.")
    if not pairing.device_public_key:
        raise HTTPException(status_code=409, detail="Párovací žádost neobsahuje šifrovací klíč headsetu.")
    existing = db.scalar(select(Device).where(Device.serial_number == pairing.serial_number))
    if existing is None:
        device = Device(name=pairing.name, serial_number=pairing.serial_number, model=pairing.model)
        db.add(device)
    else:
        device = existing
        device.name = pairing.name
        device.model = pairing.model
    pairing.status = PairingStatus.confirmed
    pairing.confirmed_at = utc_now()
    db.flush()
    pairing.device_id = device.id
    pairing_message = (
        f"Zabezpečené párování zařízení {device.name} bylo obnoveno."
        if existing is not None
        else f"Zařízení {device.name} bylo spárováno."
    )
    db.add(AuditEvent(device=device, type=EventType.pairing_confirmed, message=pairing_message))
    db.commit()
    db.refresh(device)
    return device


@app.post("/api/pairing/{pairing_id}/reject", response_model=PairingRead, tags=["pairing"])
def reject_pairing(pairing_id: str, request: Request, db: Session = Depends(get_db)) -> PairingRequest:
    admin_user(request)
    pairing = db.get(PairingRequest, pairing_id)
    if pairing is None:
        raise HTTPException(status_code=404, detail="Pairing žádost nebyla nalezena.")
    if pairing.status != PairingStatus.pending:
        raise HTTPException(status_code=409, detail="Pairing žádost již není aktivní.")
    pairing.status = PairingStatus.rejected
    db.add(AuditEvent(type=EventType.pairing_rejected, message=f"Pairing zařízení {pairing.name} byl odmítnut."))
    db.commit()
    db.refresh(pairing)
    return pairing


@app.post("/api/devices", response_model=DeviceRead, status_code=status.HTTP_201_CREATED, tags=["devices"])
def create_device(data: DeviceCreate, request: Request, db: Session = Depends(get_db)) -> Device:
    admin_user(request)
    device = Device(**data.model_dump())
    db.add(device)
    db.add(AuditEvent(device=device, type=EventType.device_registered, message=f"Zařízení {data.name} bylo registrováno."))
    try:
        db.commit()
    except IntegrityError as error:
        db.rollback()
        raise HTTPException(status_code=409, detail="Zařízení s tímto sériovým číslem již existuje.") from error
    db.refresh(device)
    return device


@app.post("/api/devices/heartbeat", response_model=DeviceHeartbeatRead, tags=["devices"])
def heartbeat(
    data: DeviceHeartbeat,
    request: Request,
    db: Session = Depends(get_db),
) -> DeviceHeartbeatRead:
    device = db.scalar(select(Device).where(Device.serial_number == data.serial_number))
    if device is None:
        raise HTTPException(status_code=404, detail="Zařízení nebylo nalezeno.")
    device.status = data.status
    device.last_seen_at = utc_now()
    device.battery_percent = data.battery_percent
    device.is_charging = data.is_charging
    device.left_controller_battery_percent = data.left_controller_battery_percent
    device.right_controller_battery_percent = data.right_controller_battery_percent
    device.firmware_version = data.firmware_version
    device.horizon_os_version = data.horizon_os_version
    device.horizon_os_update_pending = data.horizon_os_update_pending
    device.current_app = data.current_app
    device.current_app_package = data.current_app_package
    device.installed_apps = [installed_app.model_dump() for installed_app in data.installed_apps]
    encrypted_security_pin = None
    security_pin_config = db.get(SecurityPinConfig, "default")
    trusted_pairing = db.scalar(
        select(PairingRequest)
        .where(
            PairingRequest.device_id == device.id,
            PairingRequest.status == PairingStatus.confirmed,
            PairingRequest.device_public_key.is_not(None),
        )
        .order_by(desc(PairingRequest.confirmed_at))
    )
    if security_pin_config is not None and trusted_pairing is not None:
        encrypted_security_pin = encrypt_pin_for_device(
            decrypt_security_pin(security_pin_config),
            trusted_pairing.device_public_key,
        )
    if request.client is not None:
        device.ip_address = request.client.host
    pending_restart = db.scalar(
        select(Command)
        .where(
            Command.device_id == device.id,
            Command.type == CommandType.restart,
            Command.status == CommandStatus.acknowledged,
        )
        .order_by(Command.created_at.desc())
    )
    if pending_restart is not None:
        pending_restart.status = CommandStatus.completed
        pending_restart.completed_at = utc_now()
        db.add(AuditEvent(
            device=device,
            type=EventType.command_completed,
            message=f"Příkaz {getattr(pending_restart.type, 'value', pending_restart.type)} byl dokončen po restartu zařízení.",
            metadata_json={"command_id": pending_restart.id},
        ))
    pending_update = db.scalar(
        select(Command)
        .where(
            Command.device_id == device.id,
            Command.type == CommandType.update,
            Command.status == CommandStatus.acknowledged,
        )
        .order_by(Command.created_at.desc())
    )
    target_update_version = pending_update.payload.get("version") if pending_update and pending_update.payload else None
    if (
        pending_update is not None
        and target_update_version
        and data.firmware_version
        and (
            target_update_version == data.firmware_version
            or is_newer_version(data.firmware_version, target_update_version)
        )
    ):
        pending_update.status = CommandStatus.completed
        pending_update.completed_at = utc_now()
        db.add(AuditEvent(
            device=device,
            type=EventType.command_completed,
            message="Příkaz aktualizace byl dokončen po nahlášení nové verze Orbit Agenta.",
            metadata_json={"command_id": pending_update.id},
        ))
    db.add(AuditEvent(device=device, type=EventType.heartbeat, message=f"Heartbeat zařízení {device.name}."))
    db.commit()
    db.refresh(device)
    return DeviceHeartbeatRead.model_validate(device).model_copy(
        update={"security_pin_ciphertext": encrypted_security_pin}
    )


@app.delete("/api/devices/{device_id}", status_code=status.HTTP_204_NO_CONTENT, tags=["devices"])
def delete_device(device_id: str, request: Request, db: Session = Depends(get_db)) -> None:
    admin_user(request)
    device = db.get(Device, device_id)
    if device is None:
        raise HTTPException(status_code=404, detail="Zařízení nebylo nalezeno.")
    db.delete(device)
    db.commit()


@app.post(
    "/api/devices/{device_id}/deregister",
    status_code=status.HTTP_204_NO_CONTENT,
    tags=["devices"],
)
def deregister_device(
    device_id: str,
    data: DeviceDeregister,
    db: Session = Depends(get_db),
) -> None:
    device = db.get(Device, device_id)
    if device is None:
        raise HTTPException(status_code=404, detail="Zařízení nebylo nalezeno.")
    challenge = decode_device_deregistration_challenge(data.challenge_token)
    if (
        challenge.get("device_id") != device.id
        or challenge.get("serial_number") != device.serial_number
        or not hmac.compare_digest(str(challenge.get("nonce", "")), data.nonce)
    ):
        raise HTTPException(status_code=403, detail="Ověření odebrání zařízení není platné.")
    pairing = db.scalar(
        select(PairingRequest)
        .where(
            PairingRequest.device_id == device.id,
            PairingRequest.status == PairingStatus.confirmed,
            PairingRequest.device_public_key.is_not(None),
        )
        .order_by(desc(PairingRequest.confirmed_at))
    )
    if pairing is None:
        raise HTTPException(status_code=403, detail="Zařízení nemá ověřený párovací klíč.")
    db.delete(device)
    db.commit()


@app.get(
    "/api/devices/{device_id}/deregistration-challenge",
    response_model=DeviceDeregistrationChallengeRead,
    tags=["devices"],
)
def get_device_deregistration_challenge(
    device_id: str,
    db: Session = Depends(get_db),
) -> DeviceDeregistrationChallengeRead:
    device = db.get(Device, device_id)
    if device is None:
        raise HTTPException(status_code=404, detail="Zařízení nebylo nalezeno.")
    pairing = db.scalar(
        select(PairingRequest)
        .where(
            PairingRequest.device_id == device.id,
            PairingRequest.status == PairingStatus.confirmed,
            PairingRequest.device_public_key.is_not(None),
        )
        .order_by(desc(PairingRequest.confirmed_at))
    )
    if pairing is None:
        raise HTTPException(status_code=403, detail="Zařízení nemá ověřený párovací klíč.")
    challenge_token, nonce = create_device_deregistration_challenge(device.id, device.serial_number)
    return DeviceDeregistrationChallengeRead(
        challenge_token=challenge_token,
        encrypted_nonce=encrypt_pin_for_device(nonce, pairing.device_public_key),
    )


@app.get("/api/devices/{device_id}/commands", response_model=list[CommandRead], tags=["commands"])
def list_commands(
    device_id: str,
    limit: int = Query(default=50, ge=1, le=200),
    db: Session = Depends(get_db),
) -> list[Command]:
    if db.get(Device, device_id) is None:
        raise HTTPException(status_code=404, detail="Zařízení nebylo nalezeno.")
    return list(db.scalars(select(Command).where(Command.device_id == device_id).order_by(Command.created_at.desc()).limit(limit)))


@app.post("/api/devices/{device_id}/commands", response_model=CommandRead, status_code=status.HTTP_201_CREATED, tags=["commands"])
def create_command(device_id: str, data: CommandCreate, request: Request, db: Session = Depends(get_db)) -> Command:
    if data.type == CommandType.update:
        admin_user(request)
    device = db.get(Device, device_id)
    if device is None:
        raise HTTPException(status_code=404, detail="Zařízení nebylo nalezeno.")
    active_command = db.scalar(
        select(Command)
        .where(
            Command.device_id == device_id,
            Command.status.in_((
                CommandStatus.queued,
                CommandStatus.sent,
                CommandStatus.acknowledged,
            )),
        )
        .limit(1)
    )
    if active_command is not None:
        raise HTTPException(
            status_code=409,
            detail="Headset ještě nepotvrdil dokončení předchozího příkazu.",
        )
    payload = data.payload
    if data.type == CommandType.update:
        latest = db.scalar(select(UpdatePackage).order_by(desc(UpdatePackage.created_at)).limit(1))
        apk_path = update_apk_path(latest.checksum) if latest is not None else None
        if latest is None or not latest.download_url or apk_path is None or not apk_path.is_file():
            raise HTTPException(status_code=409, detail="Není dostupná žádná aktualizace Orbit Agenta.")
        if device.firmware_version and not is_newer_version(latest.version, device.firmware_version):
            raise HTTPException(status_code=409, detail="Headset už používá nejnovější verzi Orbit Agenta.")
        payload = {
            "version": latest.version,
            "download_url": latest.download_url,
            "checksum": latest.checksum,
        }
    command = Command(device_id=device_id, type=data.type, payload=payload)
    db.add(command)
    db.add(AuditEvent(device=device, type=EventType.command_created, message=f"Naplánován příkaz: {data.type.value}."))
    db.commit()
    db.refresh(command)
    return command


@app.patch("/api/devices/{device_id}/commands/{command_id}", response_model=CommandRead, tags=["commands"])
def update_command(
    device_id: str,
    command_id: str,
    data: CommandUpdate,
    db: Session = Depends(get_db),
) -> Command:
    command = db.scalar(select(Command).where(Command.id == command_id, Command.device_id == device_id))
    if command is None:
        raise HTTPException(status_code=404, detail="Příkaz nebyl nalezen.")
    command.status = data.status
    command.error_message = data.error_message
    if data.status in (CommandStatus.completed, CommandStatus.failed):
        command.completed_at = utc_now()
        db.add(AuditEvent(
            device=command.device,
            type=EventType.command_completed,
            message=f"Příkaz {getattr(command.type, 'value', command.type)} byl dokončen se stavem {data.status.value}.",
            metadata_json={"command_id": command.id, "error_message": data.error_message},
        ))
    db.commit()
    db.refresh(command)
    return command


@app.get("/api/events", response_model=list[EventRead], tags=["events"])
def list_events(
    limit: int = Query(default=50, ge=1, le=200),
    db: Session = Depends(get_db),
) -> list[AuditEvent]:
    return list(db.scalars(select(AuditEvent).order_by(AuditEvent.created_at.desc()).limit(limit)))
