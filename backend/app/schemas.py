from datetime import datetime
from enum import StrEnum

from pydantic import BaseModel, ConfigDict, Field

from .models import CommandStatus, CommandType, DeviceStatus, EventType, PairingStatus, UserRole


class SetupCreate(BaseModel):
    username: str = Field(min_length=3, max_length=120, pattern=r"^[a-zA-Z0-9._-]+$")
    password: str = Field(min_length=12, max_length=128)


class LoginCreate(BaseModel):
    username: str = Field(min_length=1, max_length=120)
    password: str = Field(min_length=1, max_length=128)


class PasswordChange(BaseModel):
    current_password: str = Field(min_length=1, max_length=128)
    new_password: str = Field(min_length=12, max_length=128)


class UserCreate(BaseModel):
    username: str = Field(min_length=3, max_length=120, pattern=r"^[a-zA-Z0-9._-]+$")
    password: str = Field(min_length=12, max_length=128)
    role: UserRole = UserRole.user


class UserRoleUpdate(BaseModel):
    role: UserRole


class UserRead(BaseModel):
    id: str
    username: str
    role: UserRole
    auth_source: str
    is_initial_admin: bool
    created_at: datetime
    model_config = ConfigDict(from_attributes=True)


class DirectoryAuthConfigUpdate(BaseModel):
    enabled: bool = False
    server_url: str = Field(default="", max_length=500)
    base_dn: str = Field(default="", max_length=500)
    user_filter: str = Field(default="(sAMAccountName={username})", min_length=1, max_length=500)
    username_attribute: str = Field(default="sAMAccountName", min_length=1, max_length=100)
    bind_dn: str = Field(default="", max_length=500)
    bind_password: str = Field(default="", max_length=500)
    clear_bind_password: bool = False
    ignore_tls_errors: bool = False
    admin_group_dn: str = Field(default="", max_length=500)


class DirectoryAuthConfigRead(BaseModel):
    enabled: bool
    server_url: str
    base_dn: str
    user_filter: str
    username_attribute: str
    bind_dn: str
    bind_password_configured: bool
    ignore_tls_errors: bool
    admin_group_dn: str


class DirectoryAuthTestResult(BaseModel):
    success: bool
    message: str


class SecurityPinUpdate(BaseModel):
    pin: str = Field(pattern=r"^\d{6}$")


class SecurityPinRead(BaseModel):
    configured: bool


class AuthStatus(BaseModel):
    setup_required: bool
    user: UserRead | None = None


class DeviceCreate(BaseModel):
    name: str = Field(min_length=1, max_length=120)
    serial_number: str = Field(min_length=1, max_length=120)
    model: str = Field(default="Meta Quest 2", max_length=80)


class InstalledApp(BaseModel):
    package_name: str = Field(min_length=1, max_length=300)
    label: str = Field(min_length=1, max_length=300)
    version_name: str | None = Field(default=None, max_length=200)
    is_system: bool = False
    icon_base64: str | None = Field(default=None, max_length=500_000)


class DeviceRead(DeviceCreate):
    id: str
    status: DeviceStatus
    battery_percent: int | None
    is_charging: bool | None
    left_controller_battery_percent: int | None
    right_controller_battery_percent: int | None
    firmware_version: str | None
    horizon_os_version: str | None
    horizon_os_update_pending: bool
    ip_address: str | None
    current_app: str | None
    current_app_package: str | None
    installed_apps: list[InstalledApp] = Field(default_factory=list)
    last_seen_at: datetime | None
    created_at: datetime
    updated_at: datetime
    model_config = ConfigDict(from_attributes=True)


class DeviceHeartbeat(BaseModel):
    serial_number: str = Field(min_length=1, max_length=120)
    status: DeviceStatus = DeviceStatus.online
    battery_percent: int | None = Field(default=None, ge=0, le=100)
    is_charging: bool | None = None
    left_controller_battery_percent: int | None = Field(default=None, ge=0, le=100)
    right_controller_battery_percent: int | None = Field(default=None, ge=0, le=100)
    firmware_version: str | None = Field(default=None, max_length=80)
    horizon_os_version: str | None = Field(default=None, max_length=120)
    horizon_os_update_pending: bool = False
    current_app: str | None = Field(default=None, max_length=200)
    current_app_package: str | None = Field(default=None, max_length=300)
    installed_apps: list[InstalledApp] = Field(default_factory=list)


class DeviceHeartbeatRead(DeviceRead):
    security_pin_ciphertext: str | None = None


class DeviceDeregister(BaseModel):
    challenge_token: str = Field(min_length=1, max_length=2048)
    nonce: str = Field(min_length=16, max_length=128)


class DeviceDeregistrationChallengeRead(BaseModel):
    challenge_token: str
    encrypted_nonce: str


class UpdatePackageRead(BaseModel):
    id: str
    version: str
    download_url: str | None
    checksum: str | None
    created_at: datetime
    model_config = ConfigDict(from_attributes=True)


class DeviceGroupCreate(BaseModel):
    name: str = Field(min_length=1, max_length=120)
    device_ids: list[str] = Field(default_factory=list)


class DeviceGroupRead(BaseModel):
    id: str
    name: str
    device_ids: list[str] = Field(default_factory=list)
    created_at: datetime


class CommandCreate(BaseModel):
    type: CommandType
    payload: dict | None = None


class CommandRead(CommandCreate):
    id: str
    device_id: str
    status: CommandStatus
    error_message: str | None
    created_at: datetime
    completed_at: datetime | None
    model_config = ConfigDict(from_attributes=True)


class CommandUpdate(BaseModel):
    status: CommandStatus
    error_message: str | None = None


class EventRead(BaseModel):
    id: str
    device_id: str | None
    type: EventType
    message: str
    metadata_json: dict | None
    created_at: datetime
    model_config = ConfigDict(from_attributes=True)


class PairingDiscovery(BaseModel):
    name: str = Field(min_length=1, max_length=120)
    serial_number: str = Field(min_length=1, max_length=120)
    model: str = Field(default="Meta Quest 2", max_length=80)
    nonce: str = Field(min_length=16, max_length=128)
    pin: str | None = Field(default=None, pattern=r"^\d{4}$")
    pin_digest: str | None = Field(default=None, min_length=64, max_length=128)
    device_public_key: str | None = Field(default=None, max_length=2048)


class PairingRead(BaseModel):
    id: str
    name: str
    serial_number: str
    model: str
    status: PairingStatus
    expires_at: datetime
    confirmed_at: datetime | None
    device_id: str | None
    created_at: datetime
    model_config = ConfigDict(from_attributes=True)


class PairingConfirm(BaseModel):
    pin: str = Field(pattern=r"^\d{4}$")


class PairingSecurityPinRead(BaseModel):
    encrypted_pin: str


class HealthRead(BaseModel):
    status: str
    database: str
