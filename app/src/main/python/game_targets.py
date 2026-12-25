"""Multi-region GameTarget definitions for ACECRAFT launcher.

Standalone module: does not import or replace offline_server.py.

Plain dataclasses + one dict. Add a region by adding one GameTarget entry;
split into files only if the table grows large.

Data provenance:
- Asia (com.vizta.wefly): values from existing repo evidence (README.md,
  BundleAccessBackend.kt). Lobby version strings were NOT captured for Asia;
  left as None so callers fail loudly instead of serving wrong values.
- US (com.vizta.weflyam): confirmed lobby test data supplied by the task.
  Wire tag/op mapping recorded verbatim from that confirmation, even where it
  differs from sdp_schema.json (sApkUpdateAddr is tag 12 op6 here, tag 10 in
  the base schema). Confirmed capture data wins for this profile.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Dict, Mapping, Optional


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
    # Deliberately empty unless a confirmed URL exists. US: only confirmed
    # value is the tag-12 op6 field position, URL not captured here.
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


GAME_TARGETS: Dict[str, GameTarget] = {
    "as": GameTarget(
        region="as",
        package_name="com.vizta.wefly",
        # Lobby strings not captured for Asia; do not guess. Matches 375.1
        # KNOWN_ORIG_* / KNOWN_PATCHED_* in BundleAccessBackend.kt.
        logic_backup_size=13_089_888,
        logic_backup_sha256=(
            "67485e3281dc4727cb28b573488e471c3db18a88324bb89f958195deacec87fb"
        ),
        logic_patched_size=13_095_904,
        logic_patched_sha256=(
            "ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4"
        ),
    ),
    "us": GameTarget(
        region="us",
        package_name="com.vizta.weflyam",
        client_version="1.3.139.375.1",
        res_patch_version="res_patch5_usa",
        res_all_version="res_version5_usa",
        cdn_version="23",
        mini_patch_path="mini_patch_usa",
        # sApkUpdateAddr goes on tag 12 op6 for US; never written to tag 4.
        # URL itself not supplied -> left None.
        lobby_wire={
            "sClientVersion": 2,          # also tag 4 op8 variant confirmed
            "sResPatchVersion": 5,        # op6
            "sApkUpdateAddr": 12,         # op6
        },
        logic_backup_size=13_089_888,
        logic_backup_sha256=(
            "67485e3281dc4727cb28b573488e471c3db18a88324bb89f958195deacec87fb"
        ),
        logic_patched_size=13_095_904,
        logic_patched_sha256=(
            "ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4"
        ),
    ),
}

DEFAULT_REGION = "as"


def get_target(region: Optional[str] = None) -> GameTarget:
    key = (region or DEFAULT_REGION).strip().lower()
    try:
        return GAME_TARGETS[key]
    except KeyError:
        raise ValueError(f"Unknown game region: {region!r}") from None