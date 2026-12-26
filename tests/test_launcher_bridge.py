"""Unit tests for launcher_bridge.py using a pure-Python mock AndroidAesBridge."""
from __future__ import annotations

import os
import pathlib
import sys
import unittest

PYTHON_SRC = pathlib.Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "python"
if str(PYTHON_SRC) not in sys.path:
    sys.path.insert(0, str(PYTHON_SRC))

import launcher_bridge  # noqa: E402


class _MockAndroidAesBridge:
    """Mimics AndroidAesBridge (Java byte[] -> bytearray) with reversible 16-byte CBC transform."""

    @staticmethod
    def _validate(data: bytes, key: bytes, iv: bytes) -> None:
        if len(key) != 16:
            raise ValueError(f"AES-128 key must be 16 bytes, got {len(key)}")
        if len(iv) != 16:
            raise ValueError(f"AES-CBC IV must be 16 bytes, got {len(iv)}")
        if len(data) % 16 != 0:
            raise ValueError("AES/CBC/NoPadding requires a multiple of 16 bytes")

    @classmethod
    def encrypt(cls, data: bytes, key: bytes, iv: bytes) -> bytearray:
        cls._validate(data, key, iv)
        if not data:
            return bytearray()
        out = bytearray()
        prev = iv
        for off in range(0, len(data), 16):
            block = data[off : off + 16]
            xored = bytes(a ^ b for a, b in zip(block, prev))
            cipher_block = bytes((b ^ k ^ 0xA5) for b, k in zip(xored, key))
            out.extend(cipher_block)
            prev = cipher_block
        return out

    @classmethod
    def decrypt(cls, data: bytes, key: bytes, iv: bytes) -> bytearray:
        cls._validate(data, key, iv)
        if not data:
            return bytearray()
        out = bytearray()
        prev = iv
        for off in range(0, len(data), 16):
            cipher_block = data[off : off + 16]
            xored = bytes((b ^ k ^ 0xA5) for b, k in zip(cipher_block, key))
            plain_block = bytes(a ^ b for a, b in zip(xored, prev))
            out.extend(plain_block)
            prev = cipher_block
        return out


class _MockOfflineServer:
    KEY = bytes.fromhex("7d793037a0760186574b0282f2f435e7")
    IV = bytes(16)

    def __init__(self) -> None:
        self.decrypt_fn = None
        self.encrypt_fn = None
        self.backend_name = "none"

    def register_aes_cbc_backend(self, decrypt_fn, encrypt_fn, name: str = "custom") -> None:
        self.decrypt_fn = decrypt_fn
        self.encrypt_fn = encrypt_fn
        self.backend_name = name

    def get_crypto_backend_name(self) -> str:
        return self.backend_name


class LauncherBridgeTests(unittest.TestCase):
    def setUp(self) -> None:
        self.mock_server = _MockOfflineServer()
        self.backend_name = launcher_bridge._register_android_jce_aes(
            self.mock_server,
            bridge_cls=_MockAndroidAesBridge,
        )

    def test_registers_android_jce_backend_name(self) -> None:
        self.assertEqual(self.backend_name, "android_jce")
        self.assertIsNotNone(self.mock_server.encrypt_fn)
        self.assertIsNotNone(self.mock_server.decrypt_fn)

    def test_roundtrip_32_bytes_returns_pure_bytes(self) -> None:
        plaintext = b"0123456789abcdefFEDCBA9876543210"
        self.assertEqual(len(plaintext), 32)

        encrypted = self.mock_server.encrypt_fn(plaintext)
        self.assertIs(type(encrypted), bytes)
        self.assertEqual(len(encrypted), 32)
        self.assertNotEqual(encrypted, plaintext)

        decrypted = self.mock_server.decrypt_fn(encrypted)
        self.assertIs(type(decrypted), bytes)
        self.assertEqual(decrypted, plaintext)

    def test_empty_bytes_returns_pure_bytes(self) -> None:
        enc = self.mock_server.encrypt_fn(b"")
        dec = self.mock_server.decrypt_fn(b"")
        self.assertIs(type(enc), bytes)
        self.assertIs(type(dec), bytes)
        self.assertEqual(enc, b"")
        self.assertEqual(dec, b"")

    def test_non_multiple_of_16_raises_value_error(self) -> None:
        for bad_len in (15, 17):
            payload = b"x" * bad_len
            with self.assertRaises(ValueError):
                self.mock_server.encrypt_fn(payload)
            with self.assertRaises(ValueError):
                self.mock_server.decrypt_fn(payload)


class AdminPortTests(unittest.TestCase):
    def test_env_override(self) -> None:
        old = os.environ.get("ACE_ADMIN_PORT")
        os.environ["ACE_ADMIN_PORT"] = "19999"
        try:
            self.assertEqual(launcher_bridge._resolve_admin_port(), 19999)
        finally:
            if old is None:
                os.environ.pop("ACE_ADMIN_PORT", None)
            else:
                os.environ["ACE_ADMIN_PORT"] = old

    def test_out_of_range_env_falls_back(self) -> None:
        old = os.environ.get("ACE_ADMIN_PORT")
        try:
            for bad in ("0", "65536", "-1", "abc", ""):
                os.environ["ACE_ADMIN_PORT"] = bad
                self.assertEqual(launcher_bridge._resolve_admin_port(), 18081)
        finally:
            if old is None:
                os.environ.pop("ACE_ADMIN_PORT", None)
            else:
                os.environ["ACE_ADMIN_PORT"] = old

    def test_default_avoids_8080(self) -> None:
        old = os.environ.pop("ACE_ADMIN_PORT", None)
        try:
            self.assertEqual(launcher_bridge._resolve_admin_port(), 18081)
        finally:
            if old is not None:
                os.environ["ACE_ADMIN_PORT"] = old


class CdnPortTests(unittest.TestCase):
    def test_default_is_18082(self) -> None:
        old = os.environ.pop("ACE_CDN_PORT", None)
        try:
            self.assertEqual(launcher_bridge._resolve_cdn_port(), 18082)
        finally:
            if old is not None:
                os.environ["ACE_CDN_PORT"] = old

    def test_env_override(self) -> None:
        old = os.environ.get("ACE_CDN_PORT")
        os.environ["ACE_CDN_PORT"] = "19082"
        try:
            self.assertEqual(launcher_bridge._resolve_cdn_port(), 19082)
        finally:
            if old is None:
                os.environ.pop("ACE_CDN_PORT", None)
            else:
                os.environ["ACE_CDN_PORT"] = old

    def test_out_of_range_env_falls_back(self) -> None:
        old = os.environ.get("ACE_CDN_PORT")
        try:
            for bad in ("0", "65536", "-1", "abc", ""):
                os.environ["ACE_CDN_PORT"] = bad
                self.assertEqual(launcher_bridge._resolve_cdn_port(), 18082)
        finally:
            if old is None:
                os.environ.pop("ACE_CDN_PORT", None)
            else:
                os.environ["ACE_CDN_PORT"] = old


class RunDataAuditTests(unittest.TestCase):
    def test_missing_audit_script_returns_unavailable_json(self) -> None:
        import json
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            raw = launcher_bridge.run_data_audit(tmp, "sig123", "2026-12-25T13:00:00Z")
            data = json.loads(raw)
            self.assertFalse(data["available"])

    def test_runs_audit_script_and_attaches_signature_and_timestamp(self) -> None:
        import json
        import tempfile

        with tempfile.TemporaryDirectory() as tmp:
            script = pathlib.Path(tmp) / "admin_data_audit.py"
            script.write_text(
                "def run_admin_data_audit(base_dir):\n"
                "    return {'ok': True, 'summary': {'OK': 17, 'WARN': 1, 'FAIL': 0}, 'checks': []}\n",
                encoding="utf-8",
            )
            raw = launcher_bridge.run_data_audit(tmp, "deadbeef01234567", "2026-12-25T13:05:00Z")
            data = json.loads(raw)
            self.assertTrue(data["available"])
            self.assertTrue(data["ok"])
            self.assertEqual(data["summary"], {"OK": 17, "WARN": 1, "FAIL": 0})
            self.assertEqual(data["tables_signature"], "deadbeef01234567")
            self.assertEqual(data["timestamp_utc"], "2026-12-25T13:05:00Z")


class StartEmbeddedServerEnvTests(unittest.TestCase):
    def test_start_embedded_server_always_sets_ace_use_local_cdn(self) -> None:
        import json
        import tempfile

        orig_env = {k: os.environ.get(k) for k in ("ACE_CODE_DIR", "ACE_DATA_DIR", "ACE_EMBEDDED", "ACE_USE_LOCAL_CDN")}
        orig_sys_path = list(sys.path)
        orig_offline_mod = sys.modules.get("offline_server")
        orig_reg = launcher_bridge._register_android_jce_aes
        try:
            with tempfile.TemporaryDirectory() as tmp:
                code_dir = pathlib.Path(tmp) / "code"
                data_dir = pathlib.Path(tmp) / "data"
                code_dir.mkdir()
                data_dir.mkdir()
                (code_dir / "offline_server.py").write_text(
                    "def start_server(**kwargs):\n"
                    "    return {'cdn_port': kwargs.get('cdn_port')}\n",
                    encoding="utf-8",
                )
                sys.modules.pop("offline_server", None)
                launcher_bridge._register_android_jce_aes = lambda _mod, bridge_cls=None: "mock_jce"

                os.environ["ACE_USE_LOCAL_CDN"] = "0"
                res_default = json.loads(
                    launcher_bridge.start_embedded_server(
                        str(code_dir), str(data_dir), "123456", admin_port=18081, cdn_port=18082
                    )
                )
                self.assertTrue(res_default["ok"])
                self.assertEqual(os.environ.get("ACE_USE_LOCAL_CDN"), "1")

                res_false = json.loads(
                    launcher_bridge.start_embedded_server(
                        str(code_dir), str(data_dir), "123456", admin_port=18081, cdn_port=18082, use_local_cdn=False
                    )
                )
                self.assertTrue(res_false["ok"])
                self.assertEqual(os.environ.get("ACE_USE_LOCAL_CDN"), "0")

                res_none = json.loads(
                    launcher_bridge.start_embedded_server(
                        str(code_dir), str(data_dir), "123456", admin_port=18081, cdn_port=18082, use_local_cdn=None
                    )
                )
                self.assertTrue(res_none["ok"])
                self.assertEqual(os.environ.get("ACE_USE_LOCAL_CDN"), "1")
        finally:
            launcher_bridge._register_android_jce_aes = orig_reg
            sys.path[:] = orig_sys_path
            if orig_offline_mod is None:
                sys.modules.pop("offline_server", None)
            else:
                sys.modules["offline_server"] = orig_offline_mod
            for k, v in orig_env.items():
                if v is None:
                    os.environ.pop(k, None)
                else:
                    os.environ[k] = v


if __name__ == "__main__":
    unittest.main()
