"""Chaquopy entry bridge between Android Kotlin service and offline_server.py."""
from __future__ import annotations

import json
import os
import sys
from pathlib import Path


def _register_android_jce_aes(offline_server_mod, bridge_cls=None) -> str:
    """Bind javax.crypto AES/CBC/NoPadding bridge using offline_server's KEY and IV."""
    if bridge_cls is None:
        from java import jclass  # type: ignore

        bridge_cls = jclass("dev.localbridge.launcher.crypto.AndroidAesBridge")

    key_bytes = bytes(offline_server_mod.KEY)
    iv_bytes = bytes(offline_server_mod.IV)

    def _decrypt(data: bytes) -> bytes:
        raw = bytes(data)
        if len(raw) % 16 != 0:
            raise ValueError("AES/CBC/NoPadding requires a multiple of 16 bytes")
        if not raw:
            return b""
        return bytes(bridge_cls.decrypt(raw, key_bytes, iv_bytes))

    def _encrypt(data: bytes) -> bytes:
        raw = bytes(data)
        if len(raw) % 16 != 0:
            raise ValueError("AES/CBC/NoPadding requires a multiple of 16 bytes")
        if not raw:
            return b""
        return bytes(bridge_cls.encrypt(raw, key_bytes, iv_bytes))

    offline_server_mod.register_aes_cbc_backend(
        _decrypt,
        _encrypt,
        name="android_jce",
    )
    return str(offline_server_mod.get_crypto_backend_name())


def _resolve_admin_port() -> int:
    """Admin UI port: ACE_ADMIN_PORT env (1-65535) when valid, else 18081.
    18081 is the default to avoid port conflicts with other local services."""
    raw = os.environ.get("ACE_ADMIN_PORT", "").strip()
    if raw.isdigit():
        val = int(raw)
        if 1 <= val <= 65535:
            return val
    return 18081


def _resolve_cdn_port() -> int:
    """Virtual MGRP CDN port: ACE_CDN_PORT env (1-65535) when valid, else 18082."""
    raw = os.environ.get("ACE_CDN_PORT", "").strip()
    if raw.isdigit():
        val = int(raw)
        if 1 <= val <= 65535:
            return val
    return 18082


def start_embedded_server(
    code_dir: str,
    data_dir: str,
    admin_pin: str,
    admin_port: int | None = None,
    cdn_port: int | None = None,
    use_local_cdn: bool | None = None,
) -> str:
    """Configure environment, register AES-128-CBC bridge, and start offline_server."""
    code_path = str(Path(code_dir).resolve())
    data_path = str(Path(data_dir).resolve())
    Path(data_path).mkdir(parents=True, exist_ok=True)

    os.environ["ACE_CODE_DIR"] = code_path
    os.environ["ACE_DATA_DIR"] = data_path
    os.environ["ACE_EMBEDDED"] = "1"
    os.environ["ACE_USE_LOCAL_CDN"] = (
        "1" if (use_local_cdn is None or bool(use_local_cdn)) else "0"
    )
    if admin_pin and len(admin_pin) == 6 and admin_pin.isdigit():
        os.environ["ACE_ADMIN_PIN"] = admin_pin

    if code_path in sys.path:
        sys.path.remove(code_path)
    sys.path.insert(0, code_path)

    import offline_server  # noqa: E402

    backend_name = _register_android_jce_aes(offline_server)
    print(f"[LAUNCHER] AES-128-CBC crypto backend: {backend_name}", flush=True)

    admin_port = admin_port if admin_port is not None else _resolve_admin_port()
    cdn_port = cdn_port if cdn_port is not None else _resolve_cdn_port()
    info = offline_server.start_server(
        host="127.0.0.1",
        login_port=3000,
        game_port=4000,
        admin_host="127.0.0.1",
        admin_port=admin_port,
        cdn_port=cdn_port,
        code_dir=code_path,
        data_dir=data_path,
        embedded=True,
        blocking=False,
    )
    resolved_cdn_port = info.get("cdn_port") if isinstance(info, dict) else cdn_port
    return json.dumps(
        {
            "ok": True,
            "crypto_backend": backend_name,
            "cdn_port": resolved_cdn_port,
            "info": info,
        }
    )


def run_data_audit(
    code_dir: str,
    tables_signature: str = "",
    timestamp_utc: str = "",
) -> str:
    """Run admin_data_audit.py read-only against code_dir without PIN or save access."""
    code_path = Path(code_dir).resolve()
    audit_file = code_path / "admin_data_audit.py"
    if not audit_file.is_file():
        return json.dumps(
            {
                "available": False,
                "reason": "admin_data_audit.py not found in active server bundle",
            }
        )

    code_str = str(code_path)
    if code_str in sys.path:
        sys.path.remove(code_str)
    sys.path.insert(0, code_str)
    # Drop cached module so switching active/ bundles loads the updated script.
    sys.modules.pop("admin_data_audit", None)
    import admin_data_audit  # noqa: E402

    result = admin_data_audit.run_admin_data_audit(code_str)
    if isinstance(result, dict):
        payload = dict(result)
    else:
        payload = {
            "ok": False,
            "summary": {"OK": 0, "WARN": 0, "FAIL": 1},
            "checks": [],
        }
    payload["available"] = True
    payload["tables_signature"] = str(tables_signature or "")
    payload["timestamp_utc"] = str(timestamp_utc or "")
    return json.dumps(payload, ensure_ascii=False)


def stop_embedded_server() -> None:
    """Stop offline_server cleanly if already imported."""
    mod = sys.modules.get("offline_server")
    if mod is not None and hasattr(mod, "stop_server"):
        mod.stop_server(timeout=3.0)
