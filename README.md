# ACECRAFT Offline Launcher (`0.5.1-beta`)

Android Foreground Service + Chaquopy launcher for running the local Python server on `127.0.0.1` (ports `3000`, `4000`, and Admin UI `18081`) in an isolated `:server` process, with Shizuku-based offline bundle management.

## Version & Build Specs
- **App Version:** `0.5.1-beta` (`versionCode 2`)
- **Gradle / AGP / Kotlin:** `8.11.1` / `8.7.3` / `2.0.21`
- **Chaquopy:** `16.1.0` (Python `3.11`)
- **ABIs:** `arm64-v8a`, `armeabi-v7a` (`minSdk 24`, `targetSdk 35`)
- **Dependencies:** `zstandard` (AES-128-CBC uses Android `javax.crypto.Cipher` with `AES/CBC/NoPadding`)

> **CI Note for `zstandard`:**
> If `zstandard` wheels for `armeabi-v7a` ever fail to resolve on GitHub Actions, change `abiFilters += listOf("arm64-v8a", "armeabi-v7a")` in `app/build.gradle.kts` to `abiFilters += listOf("arm64-v8a")`.

## Downloads
Signed release APKs (`ACECRAFT-Offline-Launcher-v*.apk`) and `SHA256SUMS.txt` are published on the [GitHub Releases](https://github.com/Tegar30/JokerCraft/releases) page.

Server bundles (`ace_server_full_*.zip`, `ace_server_code_*.zip`) and game assets are not stored in the Git tree; they are attached separately or distributed directly.

## Usage

### Prerequisites
- **Android 11+:** Shizuku installed and running via Wireless Debugging or ADB.
- **Android 7–10 (`minSdk 24`–`29`):** Uses legacy external storage permissions as fallback.
- **Game Version:** Official Play Store `com.vizta.wefly` `vCode 1313937131`.

### Server Setup
1. Open **ACECRAFT Offline Launcher** and tap **Unrestricted Battery** to prevent OEM battery savers (Samsung, Xiaomi, Oppo, Vivo) from killing `:server`.
2. Tap **Import ZIP (Full / Code Only)** and select `ace_server_full_<version>.zip` for initial setup (or `ace_server_code_<version>.zip` for code-only updates).
3. Tap **Start Server** and wait until ports `3000: ON | 4000: ON | 18081: ON` appear.
4. Tap **Open Admin UI (127.0.0.1:18081)** and use **Copy PIN** to sign in.

### Admin UI Port
The Admin UI binds to `127.0.0.1:18081` by default to avoid conflicts with other local services on port `8080`. Set the environment variable `ACE_ADMIN_PORT` (valid range `1`–`65535`) to override; out-of-range or invalid values fall back to `18081`.

### Enable Offline Mode
1. Tap **Request Shizuku Permission** and allow access.
2. Force-stop `com.vizta.wefly`.
3. Tap **Backup Original** to save the official `logic.unity3d` (`12671296` bytes) into private app storage.
4. Tap **Enable Offline Mode** to apply and verify the patched `logic.unity3d` (`12672328` bytes).

### Restore Official Game
1. Force-stop `com.vizta.wefly` and tap **Stop Server**.
2. Tap **Restore Original** and confirm `logic.unity3d` returns to `12671296` bytes before signing in to an official account.

### Diagnostics & Safety
- Use **View Log (dbg.log)** to inspect recent server and launcher service logs.
- Keep the Launcher installed to preserve `offline_save.json` inside `filesDir/user_data`.
- Always use a separate test account, as modifying files under `Android/data` carries account integrity-check risks.

## Build & Release Maintenance

### GitHub Secrets (Release Signing)
The workflow builds `assembleDebug` by default if signing secrets are absent. To build and publish signed release APKs, configure these four Repository Secrets:
- `ANDROID_KEYSTORE_B64`
- `ANDROID_KEYSTORE_PASSWORD`
- `ANDROID_KEY_ALIAS`
- `ANDROID_KEY_PASSWORD`

### Patch Asset Tag (`patch-assets-1313937131`)
The GitHub Release tag `patch-assets-1313937131` stores `logic_offline.unity3d`, which is downloaded during CI builds into `app/src/main/assets/patches/` (gitignored). Do not delete or overwrite this release tag with APK releases.

### Publishing a New Launcher Release
1. Bump `versionName` and `versionCode` in `app/build.gradle.kts` and push to `main`.
2. Create and push a version tag (for example, `v0.5.2-beta`).
3. GitHub Actions will build the signed APK, verify `logic_offline.unity3d` SHA-256, and publish `ACECRAFT-Offline-Launcher-<tag>.apk` + `SHA256SUMS.txt` to **Releases**.

### Updating for a Newer Game Version (`> vCode 1313937131`)
1. Generate a new offline patch matching the updated official `logic.unity3d`.
2. Upload the new patch to a new asset release tag.
3. Update the size/SHA-256 constants in `app/src/main/java/dev/localbridge/launcher/game/BundleAccessBackend.kt` and the download tag/SHA-256 in `.github/workflows/build-apk.yml`.

## Support
Support is optional and voluntary to help cover development time, Android device testing, and ongoing Launcher maintenance: [https://ko-fi.com/satanblessu](https://ko-fi.com/satanblessu).

Donations are strictly voluntary and do not provide exclusive builds, custom or private patches, or game assets.