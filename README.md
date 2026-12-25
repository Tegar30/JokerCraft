# JokerCraft Launcher (`0.5.2`)

Android Foreground Service + Chaquopy launcher for running the local ACECRAFT offline server on `127.0.0.1` (ports `3000`, `4000`, Admin UI `18081`, and virtual CDN `18082`) in an isolated `:server` process, with Shizuku-based offline bundle and metadata management.

## Highlights — Dual-Region Offline Support (`375.1`)
`v0.5.2` delivers full offline support for **ACECRAFT `375.1` (`1.3.143.375.1`)** across both **Asia** and **US** regions with strict per-region CDN and manifest isolation:
- **Asia:** `com.vizta.wefly` — `ClientStreamVersion` `1.3.139.371.3`, path `res_version5_gb`, `cdn_version_38`, `mini_patch_gb`.
- **US:** `com.vizta.weflyam` — `ClientStreamVersion` `1.3.139.371.6`, path `res_version5_usa`, `cdn_version_23`, `mini_patch_usa`.
- **Fixed Cross-Region CDN Mismatch:** Eliminates the Asia-to-US CDN misrouting that previously triggered ~`3 GB` download popups and `16.91 MB` Recruit downloads.
- **Verified Offline Flow:** Both Asia and US regions pass Airplane Mode testing through to the in-game lobby.

## What's New in `v0.5.2`

### Launcher Features (No ADB Required for End Users)
- **Automatic `addres.meta` Sync:** Automatically syncs per-region `addres.meta` from the game's `.mgrp_cache` directory via Shizuku or legacy storage (`MgrpMetaSyncer.kt`, no AIDL changes).
- **Isolated Virtual HTTP CDN (`127.0.0.1:18082`):** Serves local MGRP v2 headers and `addres.meta` cleanly per region, paired with a **2×2 port status indicator grid** (`3000`, `4000`, `18081`, `18082`).
- **Sanitized Export Logs:** Redacts `did`, `token`, `open_id`, `sSessionKey`, `Cookie`, `admin_sid`, `Authorization`, `ACE_ADMIN_PIN`, and 6-digit PINs; excludes save files and `admin_pin.json`; retains at most the 3 newest log ZIPs.
- **Lean MSDK Lua Offline Patch:** Bypasses the 15% `LoginCheckMSDKState` gate during offline launch (`logic_offline.unity3d`, `13,095,904` bytes, SHA-256 `ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4`).

### Server & Admin UI (`375.1` Data)
- **Updated `375.1` Tables:** `31` pilots (including Blackclaw `31000`), `41` skins (including Blackclaw `3100000` and Leo *The Rock Star* `1900001`), `39` wingmen, AceCard Phase `18`, and updated gacha pools, weights, and costs.
- **Dynamic Logic & Structured Config:** Dynamic UI counts and level/star caps, `Stage.json` `m_Type` filtering, dynamic emblem & curio slot lookups, structured curation rules in `admin_curation_config.json`, event overrides in `admin_name_overrides.json`, `mtime`-based cache invalidation, and gacha item routing via `Items.json` `m_ItemType` + `Pet.json`.
- **Hardened `/api/debug/export_report`:** Sanitizes exported logs and excludes `offline_save.json` by default (pass `?include_save=1` only when a local save backup is explicitly needed).

## Version & Build Specs
- **App Version:** `0.5.2` (`versionCode 3`)
- **Gradle / AGP / Kotlin:** `8.11.1` / `8.7.3` / `2.0.21`
- **Chaquopy:** `16.1.0` (Python `3.11`)
- **ABIs:** `arm64-v8a`, `armeabi-v7a` (`minSdk 24`, `targetSdk 35`)
- **Dependencies:** `zstandard` (AES-128-CBC uses Android `javax.crypto.Cipher` with `AES/CBC/NoPadding`)

> **CI Note for `zstandard`:**
> If `zstandard` wheels for `armeabi-v7a` ever fail to resolve on GitHub Actions, change `abiFilters += listOf("arm64-v8a", "armeabi-v7a")` in `app/build.gradle.kts` to `abiFilters += listOf("arm64-v8a")`.

## Downloads & Verified Checksums (`v0.5.2`)
Release page: [GitHub Release v0.5.2](https://github.com/Tegar30/JokerCraft/releases/tag/v0.5.2)

| Artifact | Size (bytes) | SHA-256 | Notes |
| --- | ---: | --- | --- |
| `JokerCraft-Launcher-v0.5.2.apk` | `49,420,051` | `1e255558ddcef6ec4edd0249c563fb5a71f2917cf1d2e418957700b6407de310` | Signed release APK |
| `ace_server_full_0.5.2.zip` | `3,233,860` | `980ae785b2d84f072dd250f288d69be8c6935ceb5369a6fbc764ed441752678c` | Full server + `375.1` data bundle (`min_full_version` `0.5.2`) |
| `ace_server_code_0.5.2.zip` | `178,857` | `0b19e9717b67ec0de9fa147795cdf4c5f0ed1badaf4b0180d88d223b5fda30ae` | Code-only update on top of `0.5.2` full bundle |
| `manifest.json` | `695` | `dbd7e7cb1cb576c9faa9782c799f4934f82172fb91b83af54799d9948311ec86` | OTA release manifest (`save_schema_version: 1`) |

Server bundles (`ace_server_full_*.zip`, `ace_server_code_*.zip`) and game assets are not stored in the Git tree; they are attached as release assets.

## Install & Upgrade Guide (`v0.5.2`)

### Prerequisites
- **Android 11+:** Shizuku installed and running via Wireless Debugging or ADB.
- **Android 7–10 (`minSdk 24`–`29`):** Uses legacy external storage permissions as fallback.
- **Game Version:** Official ACECRAFT `375.1` (`1.3.143.375.1`) for Asia (`com.vizta.wefly`) and/or US (`com.vizta.weflyam`).

### Upgrade & Setup Steps
1. **Install over existing Launcher:** Install `JokerCraft-Launcher-v0.5.2.apk` directly over your previous version (**do not uninstall**, so internal saves in `filesDir/user_data` stay intact).
2. **Prepare game metadata (fresh installs):** Launch the official game online at least once so `.mgrp_cache/addres.meta` is populated on the device.
3. **Import Full Bundle:** Open **JokerCraft Launcher**, tap **Unrestricted Battery** to prevent OEM battery savers from killing `:server`, then tap **Import ZIP (Full / Code Only)** and select `ace_server_full_0.5.2.zip` (required because `min_full_version` is now `0.5.2`; use `ace_server_code_0.5.2.zip` only for subsequent code-only updates on top of `0.5.2`).
4. **Start Server:** Tap **Start Server** and wait until the 2×2 grid shows `3000: ON`, `4000: ON`, `18081: ON`, and `18082: ON`.
5. **Open Admin UI:** Tap **Open Admin UI (127.0.0.1:18081)** and use **Copy PIN** to sign in.

### Admin UI Port
The Admin UI binds to `127.0.0.1:18081` by default to avoid conflicts with other local services on port `8080`. Set the environment variable `ACE_ADMIN_PORT` (valid range `1`–`65535`) to override; out-of-range or invalid values fall back to `18081`.

### Enable Offline Mode
1. Tap **Request Shizuku Permission** and allow access.
2. Select your target region (**Asia** `com.vizta.wefly` or **US** `com.vizta.weflyam`) and force-stop the game.
3. Tap **Backup Original** to save the official `logic.unity3d` into private app storage.
4. Tap **Enable Offline Mode** to sync `addres.meta` and apply/verify the patched `logic_offline.unity3d` (`13,095,904` bytes, SHA-256 `ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4`).

### Restore Official Game
1. Force-stop the game and tap **Stop Server**.
2. Tap **Restore Original** and confirm the official `logic.unity3d` is restored before signing in to an official account.

## Technical Notes & Privacy Rules
- **Never share or commit private/runtime files:** Keep `addres.meta`, `offline_save.json`, `profile_state.json`, and `admin_pin.json` out of Git commits, bug reports, and public shares. Use **Export Logs** (sanitized) when sharing diagnostics.
- **Official `375.1` `addres.meta` Case-Duplicate Note:** The official `375.1` `addres.meta` contains 1 case-only duplicate entry (`Art/darkclaw.unity3d` and `Art/DarkClaw.unity3d`). Because Android's filesystem is case-insensitive, the client may report `fileCount 1 0 0` (~`11.18 MiB`); this is an upstream manifest quirk rather than a server or launcher defect.
- **Account Safety:** Keep the Launcher installed to preserve `offline_save.json` inside `filesDir/user_data`, and always use a separate test account when modifying files under `Android/data`.

## Build & Release Maintenance

### GitHub Secrets (Release Signing)
The workflow builds `assembleDebug` by default if signing secrets are absent. To build and publish signed release APKs, configure these four Repository Secrets:
- `ANDROID_KEYSTORE_B64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

### Patch Asset Tag (`patch-assets-375-1-msdk`)
The GitHub Release tag `patch-assets-375-1-msdk` stores `logic_offline.unity3d` (SHA-256 `ba9f4c1530bd109ae1394717b77cf9a1142a5c2085fec4af8bea48a4fb997eb4`), which is downloaded during CI builds into `app/src/main/assets/patches/` (gitignored). Do not delete or overwrite this release tag with APK releases.

### Publishing a New Launcher Release
1. Bump `versionName` and `versionCode` in `app/build.gradle.kts` and push to `main`.
2. Create and push a version tag (for example, `v0.5.2`).
3. GitHub Actions will build the signed APK, verify `logic_offline.unity3d` SHA-256, and publish `JokerCraft-Launcher-<tag>.apk` + `SHA256SUMS.txt` to **Releases**.

### Updating for a Newer Game Version
1. Generate a new offline patch matching the updated official `logic.unity3d`.
2. Upload the new patch to a new asset release tag.
3. Update the size/SHA-256 constants in `app/src/main/python/game_targets.py` / `app/build.gradle.kts` and the download tag/SHA-256 in `.github/workflows/build-apk.yml`.

## Support
Support is optional and voluntary to help cover development time, Android device testing, and ongoing Launcher maintenance: [https://ko-fi.com/satanblessu](https://ko-fi.com/satanblessu).

Donations are strictly voluntary and do not provide exclusive builds, custom or private patches, or game assets.
