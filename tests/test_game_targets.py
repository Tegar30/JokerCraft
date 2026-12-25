"""Unit tests for game_targets.py."""
from __future__ import annotations

import pathlib
import sys
import unittest

PYTHON_SRC = pathlib.Path(__file__).resolve().parents[1] / "app" / "src" / "main" / "python"
if str(PYTHON_SRC) not in sys.path:
    sys.path.insert(0, str(PYTHON_SRC))

import game_targets  # noqa: E402


class GameTargetTests(unittest.TestCase):
    def test_regions_present(self) -> None:
        self.assertEqual(set(game_targets.GAME_TARGETS), {"as", "us"})

    def test_unknown_region_raises(self) -> None:
        with self.assertRaises(ValueError):
            game_targets.get_target("eu")

    def test_us_profile(self) -> None:
        us = game_targets.get_target("us")
        self.assertEqual(us.package_name, "com.vizta.weflyam")
        self.assertEqual(us.client_version, "1.3.139.375.1")
        self.assertEqual(us.res_patch_version, "res_patch5_usa")
        self.assertEqual(us.res_all_version, "res_version5_usa")
        self.assertEqual(us.cdn_version, "23")
        self.assertEqual(us.mini_patch_path, "mini_patch_usa")
        self.assertIsNone(us.apk_update_addr)
        self.assertEqual(us.lobby_wire["sApkUpdateAddr"], 12)
        self.assertEqual(us.logic_backup_size, 13_089_888)
        self.assertEqual(
            us.logic_backup_sha256,
            "67485e3281dc4727cb28b573488e471c3db18a88324bb89f958195deacec87fb",
        )
        self.assertEqual(us.logic_patched_size, 13_095_904)
        self.assertEqual(
            us.logic_patched_sha256,
            "ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4",
        )

    def test_asia_profile(self) -> None:
        as_ = game_targets.get_target("as")
        self.assertEqual(as_.package_name, "com.vizta.wefly")
        self.assertEqual(as_.logic_backup_size, 13_089_888)
        self.assertEqual(
            as_.logic_backup_sha256,
            "67485e3281dc4727cb28b573488e471c3db18a88324bb89f958195deacec87fb",
        )
        self.assertEqual(as_.logic_patched_size, 13_095_904)
        self.assertEqual(
            as_.logic_patched_sha256,
            "ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4",
        )


if __name__ == "__main__":
    unittest.main()