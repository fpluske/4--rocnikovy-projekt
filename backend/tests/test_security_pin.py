import base64
import os
import unittest
from datetime import timedelta
from types import SimpleNamespace

os.environ["DATABASE_URL"] = "sqlite://"
os.environ["AUTH_SECRET"] = "test-secret-for-security-pin"

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from fastapi import HTTPException
from sqlalchemy import select

from app import main
from app.database import Base, SessionLocal, engine
from app.models import Device, PairingRequest, PairingStatus, SecurityPinConfig, User, UserRole
from app.schemas import DeviceDeregister, DeviceHeartbeat, PairingSecurityPinRead, SecurityPinUpdate


class SecurityPinTests(unittest.TestCase):
    def setUp(self) -> None:
        Base.metadata.drop_all(bind=engine)
        Base.metadata.create_all(bind=engine)
        self.db = SessionLocal()
        self.private_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        public_key = self.private_key.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )
        self.encoded_public_key = base64.b64encode(public_key).decode("ascii")
        self.admin = User(
            username="admin",
            password_hash=main.password_digest("local-password"),
            role=UserRole.admin,
        )
        self.db.add(self.admin)
        self.db.commit()
        self.admin_request = SimpleNamespace(state=SimpleNamespace(user=self.admin))

    def tearDown(self) -> None:
        self.db.close()

    def decrypt_pin(self, ciphertext: str) -> str:
        return self.private_key.decrypt(
            base64.b64decode(ciphertext),
            padding.OAEP(
                mgf=padding.MGF1(algorithm=hashes.SHA1()),
                algorithm=hashes.SHA256(),
                label=None,
            ),
        ).decode("utf-8")

    def test_admin_pin_is_encrypted_at_rest_and_only_configuration_status_is_returned(self) -> None:
        result = main.update_security_pin(SecurityPinUpdate(pin="123456"), self.admin_request, self.db)

        config = self.db.get(SecurityPinConfig, "default")
        self.assertTrue(result.configured)
        self.assertNotEqual(config.pin_encrypted, "123456")
        self.assertEqual(main.decrypt_security_pin(config), "123456")
        self.assertEqual(main.get_security_pin(self.admin_request, self.db).model_dump(), {"configured": True})

    def test_non_admin_cannot_read_or_change_security_pin(self) -> None:
        request = SimpleNamespace(state=SimpleNamespace(user=SimpleNamespace(role=UserRole.user)))

        with self.assertRaises(HTTPException) as read_error:
            main.get_security_pin(request, self.db)
        with self.assertRaises(HTTPException) as update_error:
            main.update_security_pin(SecurityPinUpdate(pin="123456"), request, self.db)

        self.assertEqual(read_error.exception.status_code, 403)
        self.assertEqual(update_error.exception.status_code, 403)

    def test_confirmed_pairing_returns_only_pin_ciphertext_for_headset_key(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial", model="Meta Quest 3")
        self.db.add(device)
        self.db.flush()
        self.db.add(SecurityPinConfig(id="default", pin_encrypted=main.encrypt_security_pin("123456")))
        pairing = PairingRequest(
            name=device.name,
            serial_number=device.serial_number,
            model=device.model,
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            device_public_key=self.encoded_public_key,
            status=PairingStatus.confirmed,
            device_id=device.id,
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add(pairing)
        self.db.commit()

        result = main.get_pairing_security_pin(pairing.id, self.db)

        self.assertIsInstance(result, PairingSecurityPinRead)
        self.assertNotIn("123456", result.encrypted_pin)
        self.assertEqual(self.decrypt_pin(result.encrypted_pin), "123456")
        with self.assertRaises(ValueError):
            self.private_key.decrypt(
                base64.b64decode(result.encrypted_pin),
                padding.OAEP(
                    mgf=padding.MGF1(algorithm=hashes.SHA256()),
                    algorithm=hashes.SHA256(),
                    label=None,
                ),
            )

    def test_pairing_cannot_be_confirmed_until_admin_configures_security_pin(self) -> None:
        pairing = PairingRequest(
            name="Quest",
            serial_number="quest-serial",
            model="Meta Quest 3",
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            device_public_key=self.encoded_public_key,
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add(pairing)
        self.db.commit()

        with self.assertRaises(HTTPException) as error:
            main.confirm_pairing(pairing.id, SimpleNamespace(pin="1234"), self.admin_request, self.db)

        self.assertEqual(error.exception.status_code, 409)

    def test_pairing_without_headset_encryption_key_cannot_be_confirmed(self) -> None:
        self.db.add(SecurityPinConfig(id="default", pin_encrypted=main.encrypt_security_pin("123456")))
        pairing = PairingRequest(
            name="Quest",
            serial_number="quest-serial",
            model="Meta Quest 3",
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add(pairing)
        self.db.commit()

        with self.assertRaises(HTTPException) as error:
            main.confirm_pairing(pairing.id, SimpleNamespace(pin="1234"), self.admin_request, self.db)

        self.assertEqual(error.exception.status_code, 409)

    def test_existing_device_can_be_reenrolled_without_creating_a_duplicate(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial", model="Meta Quest 2")
        pairing = PairingRequest(
            name="Quest updated",
            serial_number=device.serial_number,
            model="Meta Quest 3",
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            device_public_key=self.encoded_public_key,
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add_all([
            device,
            pairing,
            SecurityPinConfig(id="default", pin_encrypted=main.encrypt_security_pin("123456")),
        ])
        self.db.commit()
        existing_device_id = device.id

        result = main.confirm_pairing(pairing.id, SimpleNamespace(pin="1234"), self.admin_request, self.db)

        self.assertEqual(result.id, existing_device_id)
        self.assertEqual(result.name, "Quest updated")
        self.assertEqual(result.model, "Meta Quest 3")
        self.assertEqual(self.db.scalar(select(Device).where(Device.serial_number == device.serial_number)).id, existing_device_id)
        self.assertEqual(self.db.get(PairingRequest, pairing.id).device_id, existing_device_id)

    def test_heartbeat_encrypts_pin_for_current_headset_key(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        self.db.add(device)
        self.db.flush()
        pairing = PairingRequest(
            name=device.name,
            serial_number=device.serial_number,
            model=device.model,
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            device_public_key=self.encoded_public_key,
            status=PairingStatus.confirmed,
            device_id=device.id,
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add_all([
            pairing,
            SecurityPinConfig(id="default", pin_encrypted=main.encrypt_security_pin("123456")),
        ])
        self.db.commit()
        attacker_key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
        attacker_public_key = attacker_key.public_key().public_bytes(
            serialization.Encoding.DER,
            serialization.PublicFormat.SubjectPublicKeyInfo,
        )

        result = main.heartbeat(
            DeviceHeartbeat.model_validate({
                "serial_number": device.serial_number,
                "security_public_key": base64.b64encode(attacker_public_key).decode("ascii"),
            }),
            SimpleNamespace(client=None),
            self.db,
        )

        self.assertEqual(self.decrypt_pin(result.security_pin_ciphertext), "123456")
        with self.assertRaises(ValueError):
            attacker_key.decrypt(
                base64.b64decode(result.security_pin_ciphertext),
                padding.OAEP(
                    mgf=padding.MGF1(algorithm=hashes.SHA1()),
                    algorithm=hashes.SHA256(),
                    label=None,
                ),
            )

    def test_device_can_deregister_itself_by_decrypting_server_challenge(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        pairing = PairingRequest(
            name=device.name,
            serial_number=device.serial_number,
            model=device.model,
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            device_public_key=self.encoded_public_key,
            status=PairingStatus.confirmed,
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add_all([device, pairing])
        self.db.flush()
        pairing.device_id = device.id
        self.db.commit()
        challenge = main.get_device_deregistration_challenge(device.id, self.db)
        nonce = self.private_key.decrypt(
            base64.b64decode(challenge.encrypted_nonce),
            padding.OAEP(
                mgf=padding.MGF1(algorithm=hashes.SHA1()),
                algorithm=hashes.SHA256(),
                label=None,
            ),
        ).decode("utf-8")

        main.deregister_device(
            device.id,
            DeviceDeregister(challenge_token=challenge.challenge_token, nonce=nonce),
            self.db,
        )

        self.assertIsNone(self.db.get(Device, device.id))

    def test_device_deregistration_rejects_an_invalid_challenge_response(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        pairing = PairingRequest(
            name=device.name,
            serial_number=device.serial_number,
            model=device.model,
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            device_public_key=self.encoded_public_key,
            status=PairingStatus.confirmed,
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add_all([device, pairing])
        self.db.flush()
        pairing.device_id = device.id
        self.db.commit()
        challenge = main.get_device_deregistration_challenge(device.id, self.db)

        with self.assertRaises(HTTPException) as error:
            main.deregister_device(
                device.id,
                DeviceDeregister(challenge_token=challenge.challenge_token, nonce="x" * 43),
                self.db,
            )

        self.assertEqual(error.exception.status_code, 403)
        self.assertIsNotNone(self.db.get(Device, device.id))

    def test_device_deregistration_rejects_a_modified_challenge_token(self) -> None:
        device = Device(name="Quest", serial_number="quest-serial")
        pairing = PairingRequest(
            name=device.name,
            serial_number=device.serial_number,
            model=device.model,
            nonce="a" * 32,
            pin_digest=main.pin_digest("a" * 32, "1234"),
            device_public_key=self.encoded_public_key,
            status=PairingStatus.confirmed,
            expires_at=main.utc_now() + timedelta(minutes=5),
        )
        self.db.add_all([device, pairing])
        self.db.flush()
        pairing.device_id = device.id
        self.db.commit()
        challenge = main.get_device_deregistration_challenge(device.id, self.db)
        nonce = self.private_key.decrypt(
            base64.b64decode(challenge.encrypted_nonce),
            padding.OAEP(
                mgf=padding.MGF1(algorithm=hashes.SHA1()),
                algorithm=hashes.SHA256(),
                label=None,
            ),
        ).decode("utf-8")
        modified_token = ("A" if challenge.challenge_token[0] != "A" else "B") + challenge.challenge_token[1:]

        with self.assertRaises(HTTPException) as error:
            main.deregister_device(
                device.id,
                DeviceDeregister(challenge_token=modified_token, nonce=nonce),
                self.db,
            )

        self.assertEqual(error.exception.status_code, 403)
        self.assertIsNotNone(self.db.get(Device, device.id))


if __name__ == "__main__":
    unittest.main()
