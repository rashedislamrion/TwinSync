# TwinSync

**TwinSync** is an offline, local-network (Wi-Fi LAN / Mobile Hotspot) Android-to-Android **Pocket Host & Controller** bridge. One Android phone acts as the **Pocket Host** while a second Android phone acts as the **Controller**, communicating directly over your local network with **no cloud servers, no internet requirement, and zero native `.so` libraries**.

---

## Core Features

- **Encrypted Pairing & Session Keys**: Ephemeral **ECDH P-256** key exchange with HKDF-SHA256 session keys, 6-digit numeric **SAS** verification for manual IP entry, and **bidirectional QR pairing** (`Show My QR` / `Scan / IP`) with HMAC-SHA256 out-of-band proof (`zxing:core:3.5.3` pure Java + Camera2 `SurfaceView`).
- **AES-256-GCM Control & Media Channels**: Authenticated, replay-protected framing across both TCP control (`WifiLanTransport`, `ControlChannel`) and UDP media (`UdpMediaChannel`).
- **Notification Bridge**: In-memory forwarding of Host notifications (`PocketNotificationListener`) with **Dismiss**, **Inline Reply (`RemoteInput`)**, **Mute**, and **Open on Host**.
- **On-Demand H.264 Screen Mirroring**: `MediaProjection` + `MediaCodec` H.264 streaming with **AIMD** bitrate adaptation, **NACK** fragment retransmission, keyframe recovery gating, and `1.5–5.0 Mbps` presets tuned for both high-end and `isLowRamDevice` Android 12 Go devices.
- **Remote Touch Control**: `AccessibilityService` (`RemoteInputService`) gesture injection supporting tap, long press, swipe, pinch, Back/Home/Recents, and text input.
- **Audio Capture & Playout**: `AudioPlaybackCapture` / `AudioRecord` with Opus/AAC encoding, adaptive `JitterBuffer`, `AudioTrack` playback, mute/unmute, and live audio status telemetry.
- **Built-in Diagnostics**: Real-time **Device Check** capability report and redacted **Session Report** copyable directly from the UI (`SessionReportBuilder`).

---

## Architecture & Package Map

Located under `app/src/main/java/com/example/twinsync/`:

| Package | Responsibility |
| :--- | :--- |
| `crypto` | ECDH P-256 pairing, SAS / QR-OOB HMAC proof, HKDF-SHA256, AES-256-GCM ciphers & `PeerKeyStore` |
| `net` | `LocalAddressGuard` (strict RFC1918/link-local numeric IP check), `NetworkBinder`, `WifiLanTransport`, `FrameCodec` |
| `link` | `LinkEngine` state machine, `PairingGuard` lockout/TTL, `QrPairingUri`, role swap & reconnect loop |
| `notif` | `PocketNotificationListener`, `HostNotificationBridge`, `NotificationBridgeReceiver`, ring buffers |
| `service` | `LinkService` (foreground link), `ScreenShareService` (`MediaProjection` + encoder), `RemoteInputService` (Accessibility) |
| `stream` | `StreamCoordinator`, `CodecLadder`, `PresetSelector`, `AimdBitrateController`, `UdpMediaChannel`, `FrameReassembler`, `TokenBucketPacer`, `H264VideoEncoder`/`Decoder` |
| `audio` | `AudioCapturePipeline`, `AudioCodec`, `AudioPlayer`, `JitterBuffer` |
| `input` | `RemoteTouchProtocol`, gesture mapping, `SafeKeyEvents` |
| `ui` | Flat bento Views (`MainActivity`, `MirrorActivity`, `PairingDialog`, `QrScanActivity`, `DeviceCheckSheet`, `PermissionsSheet`) |
| `diag` | `DeviceCheckRunner`, `EventLog`, `SessionReportBuilder` |
| `util` | `TwinSyncApp`, `AppPreferences`, `DeviceRole`, `PermissionStatus` |

---

## Tech Stack & Constraints

- **Language & UI**: Kotlin + XML Views (`ViewBinding`, zero Compose, zero Material components, flat `#F4F4F6` / `#FFFFFF` / `#18181B` / `#FF5722` design tokens)
- **SDK Targets**: `minSdk = 29`, `targetSdk = 34`, `compileSdk = 37`
- **Dependencies**: Pure-Java `com.google.zxing:core:3.5.3` + AndroidX core/lifecycle (zero native `.so` binaries)
- **APK Size Budget**: `<= 3 MB` (`1,851,479` bytes in `v1.1.3`)

---

## Build & Restore Instructions

> **JDK Requirement**: Use Android Studio's embedded JDK (`jbr-21`, which includes `jmod` and `jlink`).

```bash
# 1. Clone the repository
git clone https://github.com/rashedislamrion/TwinSync.git
cd TwinSync

# 2. Run all JVM unit tests
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew testDebugUnitTest

# 3. Build QA (R8 + automation helpers) and Release APKs
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" ./gradlew assembleQa assembleRelease
```

### Prebuilt Release (`v1.1.3`)
- APK: [`dist/TwinSync-1.1.3.apk`](dist/TwinSync-1.1.3.apk) (`1,851,479` bytes)
- Checksum: [`dist/SHA256.txt`](dist/SHA256.txt)
- Guides: [`dist/INSTALL_GUIDE_BN.md`](dist/INSTALL_GUIDE_BN.md) & [`dist/ANDROID_STUDIO_NOTES_BN.md`](dist/ANDROID_STUDIO_NOTES_BN.md)

---

## Current Status (`1.1.3`)

- **JVM Unit Tests**: `155 / 155` passed (`./gradlew testDebugUnitTest`).
- **2-Emulator Suite (`S23_Sim` API 34 <-> `Tecno_Sim` API 31)**: Bidirectional QR pairing, manual IP pairing, and `CLEAN` / `HOME_WIFI_BAD` H.264 stream checks verified (`0` `.so` files, `0` release DEX privacy/automation leaks).
- **Real-Device Notes**: Physical-device validation on **Samsung Galaxy S23** (`c2.qti.avc.*`) and **Tecno Pop 6 Pro** (`c2.mtk.avc.*`) over a physical Wi-Fi router / mobile hotspot (and rear-camera QR auto-focus) is documented in [`TEST_REPORT.md`](TEST_REPORT.md) and [`DECISIONS.md`](DECISIONS.md).
