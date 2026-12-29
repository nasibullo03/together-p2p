# Together P2P Privacy Policy

Effective date: December 29, 2026  
Canonical URL: <https://github.com/nasibullo03/together-p2p/blob/main/docs/privacy-policy.en.md> · [Русская версия](privacy-policy.md)

## 1. Zero Developer Servers & No Accounts
Together P2P (`dev.together.p2p`) is an autonomous peer-to-peer application with no developer-operated backend servers, no user registration, no accounts, no advertising SDKs, and no analytics/crash telemetry services. The developer has no technical means to collect, inspect, or transmit your personal data or coordinates.

## 2. Data Processed Locally and Shared Exclusively with Your Paired Partner
- **Cryptographic keys & secrets**: `Ed25519` and `X25519` keypairs are generated locally via `BouncyCastle` and encrypted at rest inside `together_secure_vault.enc` wrapped by an `AES-256-GCM` key in Android Keystore. Location history and shared places are stored in `SQLCipher` (`AES-256`).
- **Location (`ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, optional `ACCESS_BACKGROUND_LOCATION`)**: used strictly to share your real-time position and accuracy band with your paired device, including in the background while background sharing is active and "Invisible Mode" is off.
- **Display name & profile avatar**: chosen locally (images via Android Photo Picker are re-encoded cleanly with EXIF metadata stripped) inside app-private storage (`filesDir`) and transmitted end-to-end encrypted (`Tor v3 Onion Service + Noise`) solely to your paired partner.
- **Battery level & motion state** (optional settings): shared solely with your paired device.

## 3. Third-Party Network Connections Controlled by User Settings
- **Tor network (`DIRECT`, `OBFS4`, `SNOWFLAKE`)**: embedded `tor-android` handles peer transport. When **Snowflake** bridges are enabled, connections traverse Tor Project's Snowflake broker (`fastly.net`), domain fronts, and public STUN servers (`stun.l.google.com:19302`, etc.) configured inside `IPtProxy` without revealing user coordinates or profile data.
- **Map tile providers**:
  - *MapLibre + OpenFreeMap (default)* or a user-provided custom style URL: fetches map styles/tiles over HTTPS (routed through Tor SOCKS5h with clearnet DNS disabled when "Map tiles over Tor" is enabled).
  - *Satellite imagery (Esri / ArcGIS Online)*: when explicitly selected, tiles load from `server.arcgisonline.com` (also routed through Tor if "Map tiles over Tor" is enabled).
- **GitHub Releases self-updater (`github` flavor only)**: when enabled in the direct GitHub distribution build, checks `github.com` / `api.github.com` and verifies APK SHA-256 checksums & signing certificates. The Google Play distribution (`play` flavor) completely omits all self-updater code and APK-installer actions.

## 4. Camera (`CAMERA`), Motion Sensor, Widget, and Diagnostics
- **Camera** is requested strictly during QR pairing to scan your partner's code; no photos or frames are stored or uploaded.
- **Motion sensor** (`Sensor.TYPE_SIGNIFICANT_MOTION`) runs locally on-device for battery efficiency without Google Play Services.
- **Home screen widget** masks sensitive partner details whenever app lock is enabled, paused, or unpaired.
- **Diagnostics**: sanitized local logs (stripped of coordinates, `.onion` addresses, bridges, IPs, and keys) stay on-device for up to 7 days and are exported as a ZIP archive only upon explicit user action.

## 5. No Ads, Trackers, or Cloud Backups
`android:allowBackup="false"` disables Android cloud backups.

## 6. Data Deletion
Tap **"Reset pair and erase all keys"** in Settings or uninstall the app to irreversibly wipe Keystore keys, the encrypted vault, SQLCipher database, map tile caches, avatars, and local diagnostics.
