"""Multi-region GameTarget definitions for ACECRAFT launcher.

Standalone module: does not import or replace offline_server.py.

Loads its single source of truth from game_targets.json located alongside this
file so Python (Chaquopy & unit tests), Gradle (verifyOfflinePatchAsset &
GeneratedGameTargets.kt), Kotlin, and check_ace_symptoms.py share identical
values without duplication.
"""
from __future__ import annotations

import json
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, Mapping, Optional

GAME_TARGETS_JSON_PATH: Path = Path(__file__).resolve().parent / "game_targets.json"


@dataclass(frozen=True)
class GameTarget:
    region: str
    package_name: str
    # Lobby identity (Cmd_Login_CheckUpgrade_SC values); None = not captured.
    client_version: Optional[str] = None
    res_patch_version: Optional[str] = None
    res_all_version: Optional[str] = None
    cdn_version: Optional[str] = None
    mini_patch_path: Optional[str] = None
    # Deliberately empty unless a confirmed URL exists.
    apk_update_addr: Optional[str] = None
    # Per-region wire tag/op confirmation (differs from base sdp_schema.json).
    lobby_wire: Mapping[str, int] = field(default_factory=dict)
    # Per-region original & patched logic.unity3d metadata.
    logic_backup_size: Optional[int] = None
    logic_backup_sha256: Optional[str] = None
    logic_patched_size: Optional[int] = None
    logic_patched_sha256: Optional[str] = None

    def to_json_dict(self) -> Dict[str, Any]:
        return {
            "region": self.region,
            "package_name": self.package_name,
            "client_version": self.client_version,
            "res_patch_version": self.res_patch_version,
            "res_all_version": self.res_all_version,
            "cdn_version": self.cdn_version,
            "mini_patch_path": self.mini_patch_path,
            "apk_update_addr": self.apk_update_addr,
            "lobby_wire": dict(self.lobby_wire),
            "logic_backup_size": self.logic_backup_size,
            "logic_backup_sha256": self.logic_backup_sha256,
            "logic_patched_size": self.logic_patched_size,
            "logic_patched_sha256": self.logic_patched_sha256,
        }


def _load_game_targets_manifest(path: Path = GAME_TARGETS_JSON_PATH) -> Dict[str, Any]:
    raw = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise ValueError(f"Expected JSON object in {path}")
    return raw


def _build_game_targets(manifest: Mapping[str, Any]) -> Dict[str, GameTarget]:
    orig = manifest["logic_original"]
    patched = manifest["logic_patched"]
    orig_size = int(orig["size_bytes"])
    orig_sha = str(orig["sha256"]).lower()
    patched_size = int(patched["size_bytes"])
    patched_sha = str(patched["sha256"]).lower()

    targets: Dict[str, GameTarget] = {}
    for region_key, cfg in manifest["regions"].items():
        wire_raw = cfg.get("lobby_wire") or {}
        targets[str(region_key)] = GameTarget(
            region=str(region_key),
            package_name=str(cfg["package_name"]),
            client_version=cfg.get("client_version"),
            res_patch_version=cfg.get("res_patch_version"),
            res_all_version=cfg.get("res_all_version"),
            cdn_version=cfg.get("cdn_version"),
            mini_patch_path=cfg.get("mini_patch_path"),
            apk_update_addr=cfg.get("apk_update_addr"),
            lobby_wire={str(k): int(v) for k, v in wire_raw.items()},
            logic_backup_size=int(cfg.get("logic_backup_size", orig_size)),
            logic_backup_sha256=str(cfg.get("logic_backup_sha256", orig_sha)).lower(),
            logic_patched_size=int(cfg.get("logic_patched_size", patched_size)),
            logic_patched_sha256=str(cfg.get("logic_patched_sha256", patched_sha)).lower(),
        )
    return targets


_MANIFEST: Dict[str, Any] = _load_game_targets_manifest()
GAME_TARGETS: Dict[str, GameTarget] = _build_game_targets(_MANIFEST)
DEFAULT_REGION: str = str(_MANIFEST.get("default_region", "as"))


def get_target(region: Optional[str] = None) -> GameTarget:
    key = (region or DEFAULT_REGION).strip().lower()
    try:
        return GAME_TARGETS[key]
    except KeyError:
        raise ValueError(f"Unknown game region: {region!r}") from None
