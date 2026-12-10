# Together P2P (Tor Onion v3) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a zero-server, ad-free, registration-free Android location-sharing app (`dev.together.p2p`) for two users over authenticated Tor v3 `.onion` services with ephemeral per-session encryption, adaptive battery-saving background tracking, selectable map providers, and full Google Play `targetSdk 36` compliance.

**Architecture:** Single-module Kotlin/Jetpack Compose Android application structured into focused packages (`crypto`, `protocol`, `storage`, `tor`, `location`, `permissions`, `map`, `ui`). Transport uses Guardian Project's in-process JNI `tor-android` (`0.4.8.17.2`) + `IPtProxy` (`5.10.0`, Snowflake/obfs4) — both verified 16 KB ELF-aligned (`0x4000`) and `compileSdk = 36` compatible — with `TorControlConnection` managing private v3 `.onion` services (`ClientAuth` + `DisableNetwork` duty-cycling). Application framing adds an ephemeral X25519 + ChaCha20-Poly1305 (`Noise`-style) handshake via BouncyCastle (`bcprov-jdk18on:1.87`), encrypted local persistence via `Room` + `SQLCipher` + Android Keystore, system `LocationManager` (no GMS location SDK), and a `MapRenderer` contract defaulting to `MapLibre 13.8.0` (OpenFreeMap) with optional build-flagged `Google Maps`.

**Tech Stack:** Gradle 9.1.0, AGP 9.0.1, Kotlin 2.3.20, JDK 17, Jetpack Compose BOM `2026.03.01` (Material 3), `info.guardianproject:tor-android:0.4.8.17.2`, `com.netzarchitekten:IPtProxy:5.10.0`, `org.bouncycastle:bcprov-jdk18on:1.87`, `net.zetetic:sqlcipher-android:4.21.0`, `org.maplibre.gl:android-sdk:13.8.0`, `com.squareup.okhttp3:okhttp:4.12.0`, `com.google.zxing:core:3.5.4`, `androidx.work:work-runtime-ktx`, `androidx.camera:camera-*`, JUnit 4 + Kotlinx Coroutines Test + Robolectric.

**Spec:** [docs/superpowers/specs/2026-12-10-together-p2p-tor-design.md](../specs/2026-12-10-together-p2p-tor-design.md)

## Global Constraints

- `minSdk = 29` (Android 10), `targetSdk = 36` (Android 16), `compileSdk = 36`, `jvmToolchain(17)`.
- Zero developer backend, zero Firebase/Analytics/AdMob/ByteDance/Pangle, and zero `com.google.android.gms:play-services-location`.
- `android:allowBackup="false"`, `android:usesCleartextTraffic="false"` (loopback `127.0.0.1` allowed only via `network_security_config.xml`), all services/receivers `android:exported="false"` except main launcher/deep-link `Activity`.
- **NEVER** declare `android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (use `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`); **NEVER** declare `READ_MEDIA_IMAGES` (use Android Photo Picker `PickVisualMedia`).
- **NEVER** execute binaries copied to `filesDir` (`W^X`); every `.so` in APK/AAB must pass `0x4000` (16 KB) ELF `LOAD` alignment.
- Mandatory Google Play **Prominent Disclosure** screen before requesting `ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`, followed separately by `ACCESS_BACKGROUND_LOCATION`.
- `LocationForegroundService` must declare `android:foregroundServiceType="location"`; stationary background mode must duty-cycle Tor circuits in 5–10 minute check-in windows (`≤ 3–5%` / 8h battery target) plus immediate wake on `SignificantMotion` or ≥ 50 m displacement.
- Mutual 2-way pairing (`A ↔ B`) required before starting `.onion` connectivity so Tor v3 Client Authorization is active from packet zero.
- `MapRenderer` defaults to Direct HTTPS `MapLibre + OpenFreeMap` (capped at 3,000 tiles / 50 MB cache) with a "Load tiles via Tor" toggle + optional `ENABLE_GOOGLE_MAPS` build-flagged provider initialized lazily with user warning.

## Review Focus

1. **Clock skew across `.onion` epoch rollover:** When Partner A is at `23:59 UTC` (`epoch N`) and Partner B is at `00:05 UTC` (`epoch N+1`), the hidden-service manager must keep both `epoch N` and `epoch N - 1` active during the ±12h overlap window so the pair never loses reachability across epoch boundaries. *(Pinned in Task 2 & Task 5 tests.)*
2. **Simultaneous Open duplicate streams:** When both phones reconnect simultaneously and dial each other's `.onion`, deterministic tie-breaking by lexicographical comparison of `IdentityPubKey` must keep one duplex session and flush `outbox_queue` without dropping frames or duplicating deliveries. *(Pinned in Task 5 tests.)*
3. **Malformed, oversized, or replayed frames on Tor stream:** A truncated length prefix, frame > 1 MiB, tampered AEAD tag, or replayed message sequence/nonce must abort the frame/session safely without OOM or plaintext leakage. *(Pinned in Task 3 tests.)*
4. **Android 15/16 `BOOT_COMPLETED` FGS blocks or revoked permissions:** On reboot, if background location was revoked or `ForegroundServiceStartNotAllowedException` occurs, `BootRestoreWorker` must not crash and must post a user-tappable "Resume location sharing" notification. *(Pinned in Task 7 tests.)*
5. **OpenFreeMap cache bounds & Tor 403/429 tile blocks:** Downloading an offline region > 3,000 tiles or > 50 MB must be blocked before queuing, and HTTP 403/429 in "Tiles over Tor" mode must surface the actionable fallback banner ("Rotate Tor Exit" / "Switch to Direct HTTPS"). *(Pinned in Task 8 tests.)*

---

### Task 1: Project Scaffold, Gradle Setup, Security Manifest & Baseline Verification

**Files:**
- Create: `gradle/wrapper/gradle-wrapper.properties`, `gradle/wrapper/gradle-wrapper.jar`, `gradlew`, `gradlew.bat` (via `gradle wrapper` or template)
- Create: `gradle/libs.versions.toml`
- Create: `settings.gradle.kts`
- Create: `build.gradle.kts`
- Create: `gradle.properties`
- Create: `.gitignore`
- Create: `app/build.gradle.kts`
- Create: `app/proguard-rules.pro`
- Create: `app/src/main/AndroidManifest.xml`
- Create: `app/src/main/res/xml/network_security_config.xml`, `app/src/main/res/xml/backup_rules.xml`, `app/src/main/res/xml/data_extraction_rules.xml`
- Create: `app/src/main/res/values/strings.xml`, `app/src/main/res/values/themes.xml`
- Create: `app/src/main/java/dev/together/p2p/TogetherApp.kt`, `app/src/main/java/dev/together/p2p/MainActivity.kt`
- Test: `app/src/test/java/dev/together/p2p/ManifestSecurityTest.kt`

**Interfaces:**
- Produces: Gradle project (`:app`), `BuildConfig.ENABLE_GOOGLE_MAPS`, `TogetherApp`, `MainActivity` entry point, dependency catalog `libs`.

- [ ] **Step 1: Initialize git repo and scaffold Gradle wrapper + root build files**

Create `.gitignore`, `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/libs.versions.toml`, and `app/build.gradle.kts` with exact verified dependencies (`agp = 9.0.1`, `kotlin = 2.3.20`, `composeBom = 2026.03.01`, `tor-android = 0.4.8.17.2`, `IPtProxy = 5.10.0`, `bcprov-jdk18on = 1.87`, `sqlcipher-android = 4.21.0`, `maplibre = 13.8.0`, `okhttp = 4.12.0`, `zxing = 3.5.4`). Configure `compileSdk = 36`, `minSdk = 29`, `targetSdk = 36`, `buildConfig = true`, and `ENABLE_GOOGLE_MAPS` boolean `buildConfigField` defaulting to `false` (plus optional `MAPS_API_KEY` manifest placeholder).

- [ ] **Step 2: Write `AndroidManifest.xml` & security XML configs + failing manifest compliance test**

Create `app/src/test/java/dev/together/p2p/ManifestSecurityTest.kt` asserting:
- `allowBackup == "false"`, `usesCleartextTraffic == "false"`
- `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` and `READ_MEDIA_IMAGES` and `com.google.android.gms.permission.AD_ID` are absent
- `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`, `INTERNET`, `ACCESS_NETWORK_STATE` are declared.

- [ ] **Step 3: Run test to verify it fails before manifest exists**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.ManifestSecurityTest"`
Expected: FAIL (manifest missing or assertions fail).

- [ ] **Step 4: Create `AndroidManifest.xml`, XML security configs, `TogetherApp`, and `MainActivity`**

Populate `network_security_config.xml` (cleartext permitted only for `127.0.0.1` loopback), `backup_rules.xml`, `data_extraction_rules.xml`, `strings.xml`, `TogetherApp`, and `MainActivity`.

- [ ] **Step 5: Run baseline build & test to verify green**

Run: `.\gradlew.bat :app:testDebugUnitTest`
Expected: PASS (`ManifestSecurityTest` green).

- [ ] **Step 6: Commit Task 1**

```bash
git add .gitignore settings.gradle.kts build.gradle.kts gradle.properties gradle app
git commit -m "chore: scaffold Android project with Tor/MapLibre deps and Play-compliant manifest"
```

---

### Task 2: Cryptographic Core, Mutual Pairing Bundles, Keystore & Epoch `.onion` Derivation

**Files:**
- Create: `app/src/main/java/dev/together/p2p/crypto/KeyModels.kt`
- Create: `app/src/main/java/dev/together/p2p/crypto/CryptoEngine.kt`
- Create: `app/src/main/java/dev/together/p2p/crypto/PairingCodec.kt`
- Create: `app/src/main/java/dev/together/p2p/crypto/SasVerifier.kt`
- Create: `app/src/main/java/dev/together/p2p/crypto/KeyStoreWrapper.kt`
- Test: `app/src/test/java/dev/together/p2p/crypto/CryptoEngineTest.kt`

**Interfaces:**
- Consumes: `org.bouncycastle:bcprov-jdk18on:1.87`
- Produces:
  - `data class IdentityKeys(val ed25519PrivateSeed: ByteArray, val ed25519Public: ByteArray, val x25519Private: ByteArray, val x25519Public: ByteArray)`
  - `data class PairBundle(val version: Int, val identityX25519Pub: ByteArray, val identityEd25519Pub: ByteArray, val clientAuthX25519Pub: ByteArray, val onionAddress: String, val pairingNonce: ByteArray)`
  - `data class EphemeralSessionKey(val x25519Private: ByteArray, val x25519Public: ByteArray, val sessionNonce: ByteArray, val createdAtUtcMs: Long)`
  - `object CryptoEngine`: `generateIdentityKeys()`, `generateClientAuthKeyPair()`, `generateEphemeralSessionKey()`, `derivePairRootSecret(selfX25519Priv, partnerX25519Pub, nonceA, nonceB)`, `deriveEpochOnionSeed(pairRootSecret, epochIndex, roleTag)`, `ed25519SeedToTorV3Address(seed32)`, `ed25519SeedToTorAddOnionKey(seed32)`, `x25519KeyToTorBase32(key32)`, `activeEpochIndices(nowUtcMs, periodSeconds)`
  - `object PairingCodec`: `encode(bundle: PairBundle): String`, `decode(raw: String): Result<PairBundle>`
  - `object SasVerifier`: `computeSasDigits(pairRootSecret): String`, `computeSasEmojis(pairRootSecret): List<String>`

- [ ] **Step 1: Write failing tests in `CryptoEngineTest.kt`**

Tests to include:
- `ephemeralSessionKeysDifferAcrossLaunches`: two consecutive `generateEphemeralSessionKey()` calls produce distinct `x25519Public`, `x25519Private`, and `sessionNonce`.
- `derivePairRootSecretIsSymmetricAndOrderIndependent`: Partner A (`privA, pubB, nonceA, nonceB`) and Partner B (`privB, pubA, nonceB, nonceA`) compute identical 32-byte `PairRootSecret` (using canonical sorting of pubkeys/nonces).
- `deterministicEpochWindowSupportsPreviousEpoch`: `activeEpochIndices(nowUtcMs, periodSeconds = 86400L)` within ±12h after midnight UTC returns `[currentEpoch, currentEpoch - 1]`; `deriveEpochOnionSeed` produces identical 32-byte seeds and valid 56-char `.onion` v3 addresses on both peers.
- `pairingCodecRoundTripAndRejectsCorruptInput`: `decode(encode(bundle))` equals input; tampered checksum/truncated URI returns failure.
- `sasVerifierIsDeterministicForPair`: identical `PairRootSecret` yields identical 6-digit and 4-emoji SAS.

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.crypto.CryptoEngineTest"`
Expected: FAIL (classes unresolved).

- [ ] **Step 3: Implement `KeyModels.kt`, `CryptoEngine.kt`, `PairingCodec.kt`, `SasVerifier.kt`, `KeyStoreWrapper.kt`**

Use BouncyCastle `Ed25519PrivateKeyParameters`, `X25519PrivateKeyParameters`, `HKDFBytesGenerator(SHA256Digest())`, Base32 RFC 4648 encoding for Tor v3 `.onion` (`base32(pubkey(32) || checksum(2) || 0x03) + ".onion"`) and X25519 Tor ClientAuth formatting (`descriptor:x25519:<base32>`). `KeyStoreWrapper` wraps/unwraps symmetric master key in `AndroidKeyStore` (`AES/GCM/NoPadding`).

- [ ] **Step 4: Run tests to verify green**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.crypto.CryptoEngineTest"`
Expected: PASS (all 5+ tests green).

- [ ] **Step 5: Commit Task 2**

```bash
git add app/src/main/java/dev/together/p2p/crypto app/src/test/java/dev/together/p2p/crypto
git commit -m "feat(crypto): add X25519/Ed25519 identity, ephemeral session keys, epoch onion derivation, and pairing codec"
```

---

### Task 3: Ephemeral Noise-Style Session Handshake, Padding & Binary Protocol Codec

**Files:**
- Create: `app/src/main/java/dev/together/p2p/protocol/PacketModels.kt`
- Create: `app/src/main/java/dev/together/p2p/protocol/FrameCodec.kt`
- Create: `app/src/main/java/dev/together/p2p/protocol/NoiseSession.kt`
- Test: `app/src/test/java/dev/together/p2p/protocol/NoiseSessionTest.kt`

**Interfaces:**
- Consumes: `CryptoEngine`, `EphemeralSessionKey`, `kotlinx.serialization` (CBOR / JSON bytes)
- Produces:
  - `sealed interface PeerMessage` (`HandshakeAuth`, `LocationPacket`, `ProfilePacket`, `PulsePacket`, `AckPacket`)
  - `enum class PulseType { WAVE, WHERE_ARE_YOU, MISS_YOU, PING_NOW }`
  - `object FrameCodec`: `padToBucket(payload: ByteArray): ByteArray`, `unpad(padded: ByteArray): ByteArray`, `writeFrame(out: OutputStream, bytes: ByteArray)`, `readFrame(input: InputStream, maxBytes: Int = 1_048_576): ByteArray`
  - `class NoiseSession`: `performInitiatorHandshake(...)`, `performResponderHandshake(...)`, `encryptMessage(msg: PeerMessage): ByteArray`, `decryptMessage(cipherFrame: ByteArray): PeerMessage`, `keyFingerprint(): String`, `close()` (zeros keys).

- [ ] **Step 1: Write failing tests in `NoiseSessionTest.kt`**

Tests to include:
- `initiatorAndResponderEstablishForwardSecretSessionAndExchangePackets`: two `NoiseSession` endpoints perform mutual handshake over piped streams, exchange `LocationPacket`, `ProfilePacket`, `PulsePacket(PING_NOW)`, and `AckPacket` faithfully.
- `twoSessionsGenerateDifferentFingerprintsAndCiphertexts`: launching two sessions with the same identity keys produces distinct `keyFingerprint()` values and ciphertexts for identical plaintext.
- `padToBucketAlignsSizesTo512_2048_16384`: short frames pad to exact 512 B; medium to 2048 B; unpadded recovers exact original bytes.
- `rejectsTamperedFrameReplayAndOversizedLength`: flipped ciphertext byte, replayed counter/nonce, or length prefix > `1_048_576` throws `SecurityException`/`IOException` without OOM.

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.protocol.NoiseSessionTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `PacketModels.kt`, `FrameCodec.kt`, `NoiseSession.kt`**

Use `ChaCha20Poly1305` (BouncyCastle) with monotonic send/receive 64-bit counters (strict anti-replay check) and ephemeral `X25519` ECDH + `PairRootSecret` binding in handshake transcript (`HKDF-SHA256`), plus `ByteArray.fill(0)` on `close()`.

- [ ] **Step 4: Run test to verify pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.protocol.NoiseSessionTest"`
Expected: PASS.

- [ ] **Step 5: Commit Task 3**

```bash
git add app/src/main/java/dev/together/p2p/protocol app/src/test/java/dev/together/p2p/protocol
git commit -m "feat(protocol): implement Noise-style ephemeral session handshake, bucket padding, and packet codec"
```

---

### Task 4: Encrypted Local Storage (`Room` + `SQLCipher` + `DataStore`) & Avatar Processor

**Files:**
- Create: `app/src/main/java/dev/together/p2p/storage/Entities.kt`
- Create: `app/src/main/java/dev/together/p2p/storage/Daos.kt`
- Create: `app/src/main/java/dev/together/p2p/storage/AppDatabase.kt`
- Create: `app/src/main/java/dev/together/p2p/storage/SecurePrefsStore.kt`
- Create: `app/src/main/java/dev/together/p2p/storage/OutboxRepository.kt`
- Create: `app/src/main/java/dev/together/p2p/storage/AvatarProcessor.kt`
- Test: `app/src/test/java/dev/together/p2p/storage/OutboxAndAvatarTest.kt`

**Interfaces:**
- Consumes: `net.zetetic:sqlcipher-android:4.21.0`, `KeyStoreWrapper`, `PacketModels`
- Produces:
  - `AppDatabase` (`partner_state`, `outbox_queue` with SQLCipher `SupportOpenHelperFactory`)
  - `OutboxRepository`: `enqueueLatestLocation(...)`, `enqueuePulse(...)`, `pendingMessages()`, `markAcked(seqId)`, `purgeExpired(nowUtcMs)`
  - `SecurePrefsStore`: stores `IdentityKeys`, `PairConfig` (partner pubkeys, `PairRootSecret`, SAS verified flag), `AppSettings` (map provider, tiles-via-Tor, bridge mode, live toggle, autostart toggle, battery sharing toggle), `wipeAll()`
  - `AvatarProcessor`: `processToWebpCleanExif(inputBytes, maxSizePx = 256, maxBytes = 65_536): ProcessedAvatar(webpBytes, sha256Hex)`

- [ ] **Step 1: Write failing tests in `OutboxAndAvatarTest.kt`** (using Robolectric + in-memory Room or JVM unit test for `OutboxRepository` logic & `AvatarProcessor`)

Tests to include:
- `outboxReplacesStaleLocationAndPreservesPulses`: enqueueing 3 `LocationPacket` items keeps only the newest location plus any pending `PulsePacket(PING_NOW)`; `markAcked` removes item; `purgeExpired` removes items older than TTL.
- `avatarProcessorProducesSquareWebpUnder64KbWithoutExif`: verifies output size ≤ 65,536 bytes, WebP header (`RIFF....WEBP`), and no EXIF/APP1/GPS markers.
- `wipeAllClearsKeysAndPartnerData`: after `wipeAll()`, pair state is `null` and identity keys are cleared.

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.storage.OutboxAndAvatarTest"`
Expected: FAIL.

- [ ] **Step 3: Implement storage entities, Room/SQLCipher DB, `SecurePrefsStore`, `OutboxRepository`, `AvatarProcessor`**

- [ ] **Step 4: Run test to verify pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.storage.OutboxAndAvatarTest"`
Expected: PASS.

- [ ] **Step 5: Commit Task 4**

```bash
git add app/src/main/java/dev/together/p2p/storage app/src/test/java/dev/together/p2p/storage
git commit -m "feat(storage): add SQLCipher Room outbox/cache, Keystore prefs, and EXIF-free WebP avatar processor"
```

---

### Task 5: Tor Transport (`tor-android` + `IPtProxy` Bridges), Client Auth & Connection Arbiter

**Files:**
- Create: `app/src/main/java/dev/together/p2p/tor/TorConfigModels.kt`
- Create: `app/src/main/java/dev/together/p2p/tor/TorTransportManager.kt`
- Create: `app/src/main/java/dev/together/p2p/tor/PluggableTransportController.kt`
- Create: `app/src/main/java/dev/together/p2p/tor/ConnectionArbiter.kt`
- Create: `app/src/main/java/dev/together/p2p/tor/PeerChannelManager.kt`
- Create: `app/src/main/java/dev/together/p2p/tor/NetworkChangeObserver.kt`
- Test: `app/src/test/java/dev/together/p2p/tor/ConnectionArbiterTest.kt`

**Interfaces:**
- Consumes: `info.guardianproject:tor-android:0.4.8.17.2`, `com.netzarchitekten:IPtProxy:5.10.0`, `CryptoEngine`, `NoiseSession`, `OutboxRepository`
- Produces:
  - `enum class TorStatus { STOPPED, BOOTSTRAPPING, CONNECTED_DIRECT, CONNECTED_SNOWFLAKE, CONNECTED_OBFS4, SLEEPING, ERROR }`
  - `enum class BridgeMode { AUTO, DIRECT_ONLY, SNOWFLAKE, CUSTOM_OBFS4 }`
  - `object ConnectionArbiter`: `shouldInitiatePrimary(selfPub, partnerPub): Boolean`, `resolveSimultaneousOpen(...)`
  - `class TorTransportManager`: manages `TorService` binding, `TorControlConnection` (`addOnion` v3 + `ClientAuth`, `onionClientAuthAdd`, `DisableNetwork 1/0` duty-cycle, `NEWNYM`, built-in Snowflake/obfs4 bridge cascade after 12s timeout), and local `ServerSocket` forwarding to `NoiseSession`
  - `class PeerChannelManager`: orchestrates connect/listen, outbox flush on handshake, `PING_NOW` / `LocationPacket` dispatch, and `NetworkChangeObserver` circuit reset.

- [ ] **Step 1: Write failing tests in `ConnectionArbiterTest.kt`**

Tests to include:
- `simultaneousOpenKeepsLowerKeyInitiatorAndFlushesOutbox`: verifies lexicographically smaller `IdentityPubKey` retains outbound stream while higher closes duplicate gracefully after handshake, and all queued outbox messages flush once.
- `bootstrapCascadeTransitionsFromDirectToSnowflakeAfterTimeout`: verifies `BridgeMode.AUTO` switches from Direct to `IPtProxy.Snowflake` after 12s timeout and respects `CUSTOM_OBFS4` when configured.
- `epochHiddenServiceRegistersCurrentAndPreviousEpochDuringOverlap`: verifies both `epoch N` and `epoch N - 1` `addOnion` descriptors are registered during overlap window.

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.tor.ConnectionArbiterTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `TorConfigModels.kt`, `PluggableTransportController.kt`, `TorTransportManager.kt`, `ConnectionArbiter.kt`, `PeerChannelManager.kt`, `NetworkChangeObserver.kt`**

- [ ] **Step 4: Run test to verify pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.tor.ConnectionArbiterTest"`
Expected: PASS.

- [ ] **Step 5: Commit Task 5**

```bash
git add app/src/main/java/dev/together/p2p/tor app/src/test/java/dev/together/p2p/tor
git commit -m "feat(tor): add in-process tor-android + IPtProxy Snowflake/obfs4 transport, ClientAuth, and arbiter"
```

---

### Task 6: System `LocationManager`, Motion Heuristics & Adaptive Foreground Service

**Files:**
- Create: `app/src/main/java/dev/together/p2p/location/TrackingModeController.kt`
- Create: `app/src/main/java/dev/together/p2p/location/SystemLocationTracker.kt`
- Create: `app/src/main/java/dev/together/p2p/location/MotionDetector.kt`
- Create: `app/src/main/java/dev/together/p2p/location/LocationForegroundService.kt`
- Test: `app/src/test/java/dev/together/p2p/location/TrackingModeControllerTest.kt`

**Interfaces:**
- Consumes: `PeerChannelManager`, `OutboxRepository`, `SecurePrefsStore`
- Produces:
  - `enum class TrackingMode { LIVE, BALANCED_BACKGROUND, PAUSED }`
  - `class TrackingModeController`: computes poll interval, sleep/wake window (`5–10 min` stationary duty-cycle, `60–120s` or `≥ 50m` moving, `5–15s` Live), handles `onSignificantMotion()`, `onLocationSample()`, `onPingNowReceived()`
  - `class LocationForegroundService`: `foregroundServiceType="location"`, persistent notification with Pause action button, manages `SystemLocationTracker` + `TorTransportManager` duty-cycle.

- [ ] **Step 1: Write failing tests in `TrackingModeControllerTest.kt`**

Tests to include:
- `stationaryBalancedModeSchedulesDutyCycleSleepAndWakesOnMotion`: transitions to stationary after stillness window, sleeps Tor between 5–10 min check-ins, and wakes immediately on `onSignificantMotion()` or ≥ 50 m displacement.
- `liveModeKeepsTunnelWarmAtShortIntervals`: verifies 5–15s interval and keeps Tor active.
- `pauseModeEmitsPausedPacketAndStopsService`: transitioning to `PAUSED` enqueues `LocationPacket(isPaused = true)` and emits stop command.

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.location.TrackingModeControllerTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `TrackingModeController.kt`, `SystemLocationTracker.kt`, `MotionDetector.kt`, `LocationForegroundService.kt`**

- [ ] **Step 4: Run test to verify pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.location.TrackingModeControllerTest"`
Expected: PASS.

- [ ] **Step 5: Commit Task 6**

```bash
git add app/src/main/java/dev/together/p2p/location app/src/test/java/dev/together/p2p/location
git commit -m "feat(location): add system LocationManager, motion heuristics, and duty-cycled location FGS"
```

---

### Task 7: Permissions Wizard, OEM Autostart Navigator & Android 15/16 `BootRestoreWorker`

**Files:**
- Create: `app/src/main/java/dev/together/p2p/permissions/PermissionStatus.kt`
- Create: `app/src/main/java/dev/together/p2p/permissions/PermissionStateChecker.kt`
- Create: `app/src/main/java/dev/together/p2p/permissions/OemAutostartNavigator.kt`
- Create: `app/src/main/java/dev/together/p2p/permissions/BootReceiver.kt`
- Create: `app/src/main/java/dev/together/p2p/permissions/BootRestoreWorker.kt`
- Test: `app/src/test/java/dev/together/p2p/permissions/BootRestoreWorkerTest.kt`

**Interfaces:**
- Consumes: `SecurePrefsStore`, `LocationForegroundService`, `WorkManager`
- Produces:
  - `PermissionStateChecker`: checks `fineLocation`, `backgroundLocation`, `notifications`, `activityRecognition`, `batteryOptimizationIgnored`
  - `OemAutostartNavigator`: builds safe `Intent` list per `Build.MANUFACTURER` (Transsion/Infinix, Xiaomi, Huawei, Oppo, Samsung) + `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` fallback
  - `BootReceiver` + `BootRestoreWorker`: Android 15/16 compliant post-boot restoration via `WorkManager` with tap-to-resume notification fallback.

- [ ] **Step 1: Write failing tests in `BootRestoreWorkerTest.kt`**

Tests to include:
- `autostartDisabledDoesNothing`: when user autostart preference is `false`, worker exits success without starting service or notifying.
- `missingPermissionOrFgsDeniedPostsResumeNotification`: when `backgroundLocation == false` OR FGS start throws `ForegroundServiceStartNotAllowedException` / `SecurityException`, worker posts tap-to-resume notification and does not crash.
- `batteryIntentNeverUsesRestrictedRequestPermissionAction`: asserts `OemAutostartNavigator.batterySettingsIntent()` uses `Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`.

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.permissions.BootRestoreWorkerTest"`
Expected: FAIL.

- [ ] **Step 3: Implement permission checker, OEM navigator, `BootReceiver`, `BootRestoreWorker`**

- [ ] **Step 4: Run test to verify pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.permissions.BootRestoreWorkerTest"`
Expected: PASS.

- [ ] **Step 5: Commit Task 7**

```bash
git add app/src/main/java/dev/together/p2p/permissions app/src/test/java/dev/together/p2p/permissions
git commit -m "feat(permissions): add permissions checker, OEM autostart helper, and Android 15/16 BootRestoreWorker"
```

---

### Task 8: Pluggable `MapRenderer`, MapLibre + OpenFreeMap Cache/Tor Guard & Optional Google Maps

**Files:**
- Create: `app/src/main/java/dev/together/p2p/map/MapModels.kt`
- Create: `app/src/main/java/dev/together/p2p/map/MapTilePolicy.kt`
- Create: `app/src/main/java/dev/together/p2p/map/DistanceFormatter.kt`
- Create: `app/src/main/java/dev/together/p2p/map/MapRenderer.kt`
- Create: `app/src/main/java/dev/together/p2p/map/MapLibreMapView.kt`
- Create: `app/src/main/java/dev/together/p2p/map/GoogleMapsOptionView.kt`
- Test: `app/src/test/java/dev/together/p2p/map/MapTilePolicyTest.kt`

**Interfaces:**
- Consumes: `org.maplibre.gl:android-sdk:13.8.0`, `BuildConfig.ENABLE_GOOGLE_MAPS`, `TorTransportManager` (SOCKS port when `tilesOverTor = true`)
- Produces:
  - `enum class MapProvider { MAPLIBRE_OPENFREEMAP_LIGHT, MAPLIBRE_OPENFREEMAP_DARK, MAPLIBRE_SATELLITE, MAPLIBRE_CUSTOM, GOOGLE_MAPS }`
  - `object MapTilePolicy`: `validateOfflineRequest(estimatedTiles, estimatedBytes): OfflineCheckResult`, `handleTileHttpError(httpCode, tilesOverTor): TileFallbackAction`
  - `@Composable fun PartnerMapView(...)` dispatching to `MapLibreMapView` or build-flagged `GoogleMapsOptionView` (lazy init + user consent prompt).

- [ ] **Step 1: Write failing tests in `MapTilePolicyTest.kt`**

Tests to include:
- `enforcesOpenFreeMapBounds`: rejects requests > `3000` tiles or > `52_428_800L` bytes (50 MB); accepts within bounds.
- `surfacesTorBlockFallbackOn403And429`: when `tilesOverTor == true` and HTTP `403` or `429` occurs, returns `TileFallbackAction.ShowTorBlockedBanner(canRotateExit = true, canSwitchDirect = true)`.
- `distanceFormatterComputesAccurateHaversine`: verifies Kyiv↔Warsaw or 150m/2.4km formatting.

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.map.MapTilePolicyTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `MapModels.kt`, `MapTilePolicy.kt`, `DistanceFormatter.kt`, `MapRenderer.kt`, `MapLibreMapView.kt`, `GoogleMapsOptionView.kt`**

Wire MapLibre HTTP client via `HttpRequestUtil.setOkHttpClient(...)` pointing to Tor SOCKS5 (`Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))`) when `tilesOverTor == true`, or direct `OkHttpClient` otherwise.

- [ ] **Step 4: Run test to verify pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.map.MapTilePolicyTest"`
Expected: PASS.

- [ ] **Step 5: Commit Task 8**

```bash
git add app/src/main/java/dev/together/p2p/map app/src/test/java/dev/together/p2p/map
git commit -m "feat(map): add MapRenderer abstraction, MapLibre OpenFreeMap cache/Tor guards, and optional Google Maps hook"
```

---

### Task 9: Jetpack Compose UI Flows (Disclosure, Permissions, Profile, Mutual QR Pairing, Map & Settings)

**Files:**
- Create: `app/src/main/java/dev/together/p2p/ui/theme/Theme.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/navigation/AppNavHost.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/WelcomeScreen.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/DisclosureScreen.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/PermissionsScreen.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/ProfileScreen.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/PairingScreen.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/QrScannerOverlay.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/MainMapScreen.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/screens/SettingsScreen.kt`
- Create: `app/src/main/java/dev/together/p2p/ui/MainViewModel.kt`
- Modify: `app/src/main/java/dev/together/p2p/MainActivity.kt`
- Test: `app/src/test/java/dev/together/p2p/ui/DisclosureAndPairingUiTest.kt`

**Interfaces:**
- Consumes: `MainViewModel` wiring `CryptoEngine`, `PairingCodec`, `SecurePrefsStore`, `AvatarProcessor`, `PeerChannelManager`, `TrackingModeController`, `PermissionStateChecker`, `OemAutostartNavigator`, `PartnerMapView`.
- Produces: Complete user experience matching Section 10 of the spec, including prominent disclosure copy, QR generator/scanner (`CameraX + ZXing`), mutual code exchange, SAS confirmation, live/queued `PING_NOW` feedback, map provider chooser dialog, optional app lock (`BiometricPrompt` / local PIN), session key fingerprint viewer, and panic wipe confirmation.

- [ ] **Step 1: Write failing UI/ViewModel tests in `DisclosureAndPairingUiTest.kt`** (Robolectric + Compose UI test rule or ViewModel state machine tests)

Tests to include:
- `disclosureScreenMustBeAcceptedBeforeLocationRequest`: verifies location permission launcher cannot fire until Prominent Disclosure "Accept" action is clicked and disclosure text contains required wording.
- `mutualPairingTransitionsToSasVerificationOnlyAfterBothCodes`: verifies entering/scanning Partner B code without sharing A's code stays at Step 2 until mutual exchange completes, then navigates to SAS verification.
- `queuedPingNowShowsNextWakeupMessageWhenPartnerSleeping`: verifies `MainViewModel` formats *"Запрос отправлен — обновится при следующем выходе на связь (≤ 10 мин)"*.
- `selectingGoogleMapsShowsPrivacyNoticeBeforeSwitching`: verifies switching `MapProvider` to `GOOGLE_MAPS` requires acknowledging the dialog first.

- [ ] **Step 2: Run test to verify failure**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.ui.DisclosureAndPairingUiTest"`
Expected: FAIL.

- [ ] **Step 3: Implement theme, `MainViewModel`, navigation, and all 7 screens + QR scanner**

- [ ] **Step 4: Run test to verify pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "dev.together.p2p.ui.DisclosureAndPairingUiTest"`
Expected: PASS.

- [ ] **Step 5: Commit Task 9**

```bash
git add app/src/main/java/dev/together/p2p/ui app/src/main/java/dev/together/p2p/MainActivity.kt app/src/test/java/dev/together/p2p/ui
git commit -m "feat(ui): implement Compose onboarding, prominent disclosure, permissions, mutual QR pairing, map, and settings"
```

---

### Task 10: Release Hardening, Play Policy Audit, 16 KB ELF Check & Device Smoke Test

**Files:**
- Create: `docs/privacy-policy.md`
- Modify: `app/proguard-rules.pro`

**Verification Commands:**
- Full JVM unit test suite: `.\gradlew.bat :app:testDebugUnitTest`
- Debug APK build: `.\gradlew.bat :app:assembleDebug`
- Dependency audit (confirm zero Ads / Firebase / GMS Location): `.\gradlew.bat :app:dependencies --configuration releaseRuntimeClasspath`
- Native `.so` 16 KB page-size alignment audit across every `.so` inside `app-debug.apk` (`libtor.so`, `libgojni.so`, `libmaplibre.so`, `libsqlcipher.so` — every `PT_LOAD` segment `p_align == 0x4000`)
- Install & launch smoke test on connected `Infinix_X6882` (`131837048V006906`) + `FGS_BOOT_COMPLETED_RESTRICTIONS` `BOOT_COMPLETED` broadcast verification.

- [ ] **Step 1: Add ProGuard keep rules (BouncyCastle, SQLCipher, Tor, MapLibre, IPtProxy) and static `docs/privacy-policy.md`**

- [ ] **Step 2: Build debug APK and run full unit test suite**

Run: `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`
Expected: PASS (0 failed tests, APK built cleanly).

- [ ] **Step 3: Run 16 KB ELF alignment check & dependency privacy audit on built APK**

Run Python ELF checker over all `lib/arm64-v8a/*.so` inside `app/build/outputs/apk/debug/app-debug.apk` + check `dependencies`.
Expected: All `.so` files show `0x4000` alignment; zero banned SDKs (`firebase`, `gms.ads`, `play-services-location`, `bytedance`, `pangle`).

- [ ] **Step 4: Install on physical device (`131837048V006906`), launch, capture layout/screenshot, and test `BOOT_COMPLETED` restriction compatibility**

Run `adb install -r`, launch `dev.together.p2p/.MainActivity`, verify welcome + disclosure UI renders with `android layout`, and run `adb shell am compat enable FGS_BOOT_COMPLETED_RESTRICTIONS dev.together.p2p` + `BOOT_COMPLETED` broadcast without crash in `logcat`.

- [ ] **Step 5: Commit Task 10**

```bash
git add docs/privacy-policy.md app/proguard-rules.pro
git commit -m "chore: add ProGuard rules, static privacy policy, and release/16KB verification"
```
