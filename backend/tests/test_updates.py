import hashlib
import json
import os
import tempfile
import unittest
from io import BytesIO
from types import SimpleNamespace
from unittest.mock import patch

os.environ["DATABASE_URL"] = "sqlite://"
os.environ["AUTH_SECRET"] = "test-secret-for-updates"

from fastapi import HTTPException
from sqlalchemy import select

from app import main
from app.database import Base, SessionLocal, engine
from app.models import Command, CommandStatus, CommandType, Device, UpdatePackage, UserRole
from app.schemas import CommandCreate, DeviceHeartbeat


class UpdatePackageTests(unittest.TestCase):
    def setUp(self) -> None:
        Base.metadata.drop_all(bind=engine)
        Base.metadata.create_all(bind=engine)
        self.db = SessionLocal()
        self.storage = tempfile.TemporaryDirectory()
        self.previous_storage_dir = main.settings.update_storage_dir
        self.previous_repository = main.settings.github_repository
        main.settings.update_storage_dir = self.storage.name
        main.settings.github_repository = "fpluske/4--rocnikovy-projekt"

    def tearDown(self) -> None:
        self.db.close()
        self.storage.cleanup()
        main.settings.update_storage_dir = self.previous_storage_dir
        main.settings.github_repository = self.previous_repository

    def release_response(self, apk: bytes, checksum: str) -> bytes:
        release = {
            "tag_name": "v1.2.3",
            "assets": [{
                "name": "orbit-agent-1.2.3.apk",
                "browser_download_url": "https://github.com/fpluske/4--rocnikovy-projekt/releases/download/v1.2.3/orbit-agent-1.2.3.apk",
                "digest": f"sha256:{checksum}",
                "size": len(apk),
            }],
        }
        return json.dumps(release).encode()

    def test_release_apk_is_downloaded_verified_and_served_from_backend_cache(self) -> None:
        apk = b"apk-content"
        checksum = hashlib.sha256(apk).hexdigest()
        with patch.object(
            main.urllib.request,
            "urlopen",
            side_effect=[BytesIO(self.release_response(apk, checksum)), BytesIO(apk)],
        ):
            main.refresh_github_update()

        package = self.db.scalar(select(UpdatePackage).where(UpdatePackage.version == "1.2.3"))
        self.assertIsNotNone(package)
        apk_path = main.update_apk_path(checksum)
        self.assertEqual(apk_path.read_bytes(), apk)
        self.assertEqual(package.download_url, "/api/updates/1.2.3/download")
        self.assertEqual(main.latest_update(self.db).version, "1.2.3")
        self.assertEqual(main.download_update("1.2.3", self.db).path, apk_path)

    def test_apk_with_wrong_digest_is_not_published(self) -> None:
        apk = b"apk-content"
        wrong_checksum = "0" * 64
        with patch.object(
            main.urllib.request,
            "urlopen",
            side_effect=[BytesIO(self.release_response(apk, wrong_checksum)), BytesIO(apk)],
        ):
            main.refresh_github_update()

        self.assertIsNone(self.db.scalar(select(UpdatePackage)))
        self.assertIsNone(main.latest_update(self.db))

    def test_version_comparison_pads_missing_components(self) -> None:
        self.assertTrue(main.is_newer_version("1.2.10", "1.2.9"))
        self.assertFalse(main.is_newer_version("1.2.0", "1.2"))

    def test_regular_user_cannot_queue_agent_update(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        self.db.add(device)
        self.db.commit()
        request = SimpleNamespace(state=SimpleNamespace(user=SimpleNamespace(role=UserRole.user)))

        with self.assertRaises(HTTPException) as error:
            main.create_command(device.id, CommandCreate(type=CommandType.update), request, self.db)

        self.assertEqual(error.exception.status_code, 403)
        self.assertIsNone(self.db.scalar(select(Command)))

    def test_regular_user_can_still_queue_non_update_commands(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        self.db.add(device)
        self.db.commit()
        request = SimpleNamespace(state=SimpleNamespace(user=SimpleNamespace(role=UserRole.user)))

        command = main.create_command(device.id, CommandCreate(type=CommandType.restart), request, self.db)

        self.assertEqual(command.type, CommandType.restart)

    def test_heartbeat_completes_acknowledged_update_when_new_version_is_reported(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        self.db.add(device)
        self.db.flush()
        command = Command(
            device_id=device.id,
            type=CommandType.update,
            status=CommandStatus.acknowledged,
            payload={"version": "1.2.3"},
        )
        self.db.add(command)
        self.db.commit()

        main.heartbeat(
            DeviceHeartbeat(serial_number=device.serial_number, firmware_version="1.2.3"),
            SimpleNamespace(client=None),
            self.db,
        )

        self.db.refresh(command)
        self.assertEqual(command.status, CommandStatus.completed)
        self.assertIsNotNone(command.completed_at)

    def test_heartbeat_does_not_complete_update_when_version_is_unchanged(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        self.db.add(device)
        self.db.flush()
        command = Command(
            device_id=device.id,
            type=CommandType.update,
            status=CommandStatus.acknowledged,
            payload={"version": "1.2.3"},
        )
        self.db.add(command)
        self.db.commit()

        main.heartbeat(
            DeviceHeartbeat(serial_number=device.serial_number, firmware_version="1.2.2"),
            SimpleNamespace(client=None),
            self.db,
        )

        self.db.refresh(command)
        self.assertEqual(command.status, CommandStatus.acknowledged)
        self.assertIsNone(command.completed_at)

    def test_heartbeat_completes_update_when_newer_version_is_reported(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        self.db.add(device)
        self.db.flush()
        command = Command(
            device_id=device.id,
            type=CommandType.update,
            status=CommandStatus.acknowledged,
            payload={"version": "1.2.3"},
        )
        self.db.add(command)
        self.db.commit()

        main.heartbeat(
            DeviceHeartbeat(serial_number=device.serial_number, firmware_version="1.2.4"),
            SimpleNamespace(client=None),
            self.db,
        )

        self.db.refresh(command)
        self.assertEqual(command.status, CommandStatus.completed)
