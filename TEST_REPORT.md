# TwinSync Test Report — Version 1.1.0 (Real-Device Reliability & Easy Pairing)

**Document Date**: 2026-12-04  
**Milestone**: PROMPT 11 — TwinSync `1.1.0` (`versionCode = 5`, `versionName = "1.1.0"`)  
**Package**: `com.example.twinsync`  
**Release Artifact**: [`dist/TwinSync-1.1.0.apk`](file:///Users/rashedislam/Desktop/TwinSync/dist/TwinSync-1.1.0.apk)  
**Artifact SHA-256**: `a3227e0dc829901e300958380b0f5c67f13359a8866b5dff7f646650201f30d0`  
**Artifact Size**: `1,844,631 bytes (1.76 MiB)` (Budget: `<= 3.0 MB`)  
**Distribution Bundle**: [`dist/TwinSync-1.1.0-package.zip`](file:///Users/rashedislam/Desktop/TwinSync/dist/TwinSync-1.1.0-package.zip)  
**Primary Verification Log**: [`docs/verification/evidence_prompt11.txt`](file:///Users/rashedislam/Desktop/TwinSync/docs/verification/evidence_prompt11.txt)

---

## Executive Summary

TwinSync `1.1.0` passed the full Prompt 11 verification suite on the final unchanged binary across JVM unit tests, emulator SelfTests 1–4, two-emulator `netshim` network impairment benchmarks (`S23_Sim` Android 14 API 34 + `Tecno_Sim` Android 12 API 31), QR/Hotspot pairing flows, 5-minute memory/thread/power budget runs, `1.0.0 -> 1.1.0` in-place upgrade smoke tests, and 5,000-event Monkey stress tests on both emulators.

### Key Results Matrix (Final Unchanged 1.1.0 Build)

| Check Category | Status | Target Threshold | Measured Result | Evidence Pointer |
|---|:---:|---|---|---|
| **JVM Unit Tests** | **PASS** | 100% pass, 0 fail | **151 / 151 PASS** (0 fail, 0 err, 0 skip) | `evidence_prompt11.txt: L1848` |
| **Release APK Footprint** | **PASS** | `<= 3.0 MB`, `0 .so` | **1,844,631 bytes (1.76 MiB)**, **0 `.so`** | `dist/SHA256.txt`, `L1846` |
| **Signature & Badging** | **PASS** | Valid v3 cert, `vCode=5` | **CN=TwinSync**, `versionCode=5`, `versionName=1.1.0` | `apksigner` / `aapt2` |
| **SelfTests 1–4** | **PASS** | All 4 suites pass | **SelfTest1–4 ALL PASS / ALL_PASS** | `steps/10377` / `L1851+` |
| **Forward `CLEAN` (60s)** | **PASS** | `SSIM >= 0.85`, `loss <= 1%` | **13.34 fps**, **0.0% loss**, **2.84% freeze**, **SSIM 0.8614** | `L1898` |
| **Forward `HOME_WIFI_BAD` (5m)** | **PASS** | `avg_fps >= 4.0`, `0` drops | **4.37 fps**, **SSIM 0.8536**, **0** link lost, **0** reconn | `L1920` |
| **Reverse `Tecno -> S23`** | **PASS** | Both `CLEAN` & `BAD` | `CLEAN` **14.68 fps** (`0.0%` loss); `BAD` **4.62 fps** | `L1979`, `L1999`, `L2000` |
| **Audio (Opus & Forced AAC)** | **PASS** | 440 Hz Goertzel, Mute/Unmute | Fwd Opus **128 ms** med; AAC **238 ms** med; Rev **118.5 ms** | `L2143–L2160` |
| **QR Pairing (`ZXing + Cam2`)** | **PASS** | `<= 8 fps`, zero leak, auto-SAS | **`<= 8 fps`**, close delta **`+0.32 MB`**, auto-confirmed | `L2191` |
| **Hotspot & Mirror HUD** | **PASS** | `ap0` detect, 0 px overlap | `HOTSPOT_OWNER` + Gateway connect + **0** overlap | `L2214` |
| **Tecno Cold Idle PSS** | **PASS** | Low idle footprint, 0 hooks | **25.75 MB** (`J+N=16.46 MB`, `19` thr, 0 alarms/jobs) | `L2225–L2226` |
| **5-Min Streaming PSS & RT** | **PASS** | `<= 65 MB`/side, RT `nice` | Host **42.56 MB**, Tecno **53.12 MB**; `nice=-4/-19` | `L2238`, `L2246` |
| **Post-Close & Stop Cleanup** | **PASS** | 0 threads/displays/notifs | `leftoverTwinSyncThreads=[]`, 0 hooks, 0 notifications | `L2246` |
| **1.0.0 -> 1.1.0 Release Upgrade** | **PASS** | `install -r`, `AUTOMATION=false` | Upgraded cleanly on Tecno & S23 + UI Smoke PASS | `L2339+` |
| **Monkey Stress (Release)** | **PASS** | 5,000 events x 2 devices | **5,000 / 5,000** on Tecno & S23 (**0 crashes, 0 ANRs**) | `L2339–L2378` |
| **Physical Hardware Lab** | **NOT RUN** | S23 & Tecno Pop 6 Pro USB | **NOT RUN** (emulator-only session; see below) | Section 3 |

---

## 1. Key Fixes Verified in `1.1.0`

1. **Stream Reliability (`HOME_WIFI_BAD`)**: Fixed `UdpMediaChannel` NACK expiry (`120 ms -> 280 ms`), batch size (`12 -> 24`), hold limit (`220 ms`), and `KeyframeRequestLimiter` ceiling (`3.2s -> 1.0s`), eliminating the 1.0.0 0-fps stall (`0.0 fps / 100% freeze -> 4.37 fps / 0 link drops`).
2. **Audio Reliability**: Eliminated `AudioPlayer` `JitterBuffer` TOCTOU input-buffer orphan race (`pendingPacket`), added positive clock-drift rebase in `JitterBuffer` (fixing Forced AAC), preserved `UNAVAILABLE_PERMISSION` across teardown, and applied `THREAD_PRIORITY_URGENT_AUDIO` (`nice=-19`).
3. **Easy Pairing (`QR + Hotspot`)**: Added pure-Java `zxing:core:3.5.3` + `Camera2` (`SurfaceView`, `<= 8 fps`, on-demand `CAMERA` permission, HMAC auto-confirm), Recent Hosts, Paste, and guided `NO WI-FI? USE PHONE HOTSPOT` flows with `ap0`/`swlan`/`softap`/`rndis` routing.
4. **Tecno Optimization & Clean Teardown**: Applied `THREAD_PRIORITY_DISPLAY` (`nice=-4`) to video encode/decode threads and fixed `LinkService.stopAndCleanup()` race that left a stale notification on Android 14.
5. **Diagnostics**: Added redacted `SessionReportBuilder` (`SESSION REPORT • COPY`) in both Diagnostics sheet and Mirror Info sheet.

---

## 2. Explicit `NOT RUN` Hardware Checks (Emulator Limitations)

1. **Real Device Hardware Encoders/Decoders (`c2.qti.avc.*` on S23, `c2.mtk.avc.*` on Tecno)**:
   - **Status**: **NOT RUN** (emulators use software `c2.android.avc.encoder` Step 5 at `384x848`/`400x864` and `c2.goldfish.h264.decoder`).
2. **Physical Wi-Fi Radio, Real Mobile Hotspot AP & OEM Battery Managers (HiOS Phone Master / One UI Auto Blocker)**:
   - **Status**: **NOT RUN** (emulators use `netshim` UDP/TCP proxy over `adb reverse`/`redir` and synthetic `HOTSPOT_OWNER` mode).
3. **Physical Rear Camera Auto-Focus QR Scanning**:
   - **Status**: **NOT RUN** (`Camera2` pipeline & ZXing decoder were verified on emulator using cropped `ivHostQr` test image; physical lens focus/low-light behavior requires physical phones).

---

## 3. Release Deliverables

- [`dist/TwinSync-1.1.0.apk`](file:///Users/rashedislam/Desktop/TwinSync/dist/TwinSync-1.1.0.apk) (`1,844,631 bytes`)
- [`dist/SHA256.txt`](file:///Users/rashedislam/Desktop/TwinSync/dist/SHA256.txt)
- [`dist/INSTALL_GUIDE_BN.md`](file:///Users/rashedislam/Desktop/TwinSync/dist/INSTALL_GUIDE_BN.md)
- [`dist/ANDROID_STUDIO_NOTES_BN.md`](file:///Users/rashedislam/Desktop/TwinSync/dist/ANDROID_STUDIO_NOTES_BN.md)
- [`dist/TwinSync-1.1.0-package.zip`](file:///Users/rashedislam/Desktop/TwinSync/dist/TwinSync-1.1.0-package.zip) (`912,472 bytes`)
- [`docs/verification/evidence_prompt11.txt`](file:///Users/rashedislam/Desktop/TwinSync/docs/verification/evidence_prompt11.txt)

---

## 4. `1.1.1` Delta Verification (`versionCode = 6`)

- **Unit Tests (`./gradlew testDebugUnitTest`)**: `152` total, `152` passed, `0` failed, `0` skipped.
- **Release APK**: [`dist/TwinSync-1.1.1.apk`](file:///Users/rashedislam/Desktop/TwinSync/dist/TwinSync-1.1.1.apk) (`1,847,056 bytes`, `0` `.so` files, `TwinSyncUI` / `STATS_TICK` / `KF_REQ` log strings stripped from release `classes.dex`; SHA-256 in [`dist/SHA256.txt`](file:///Users/rashedislam/Desktop/TwinSync/dist/SHA256.txt)).
- **Fast 2-Emulator Check (`docs/verification/run_p11_v111_fast.py`)**:
  - **Bidirectional QR (`S23_ShowQR -> Tecno_Scan` & `Tecno_ShowQR -> S23_Scan`)**: Both connected (`appVersion=1.1.1`).
  - **Forward `S23_Sim -> Tecno_Sim` `CLEAN` (30s)**: `ticks=42`, `avg_fps=12.76`, `med_kbps=166`, `ssim_mean=0.8667`, `freeze_ratio=3.45%`, `ctrl_loss=0.0%`, `kf_reqs=0`, `link_lost=0`, `reconnecting_seen=0`.
  - **Forward `S23_Sim -> Tecno_Sim` `HOME_WIFI_BAD` (30s)**: `ticks=37`, `avg_fps=6.78`, `med_kbps=1301`, `ssim_mean=0.8667`, `freeze_ratio=59.14%`, `ctrl_loss=11.21%`, `kf_reqs=42`, `link_lost=0`, `reconnecting_seen=0`.
  - **Reverse `Tecno_Sim -> S23_Sim` `CLEAN` (30s)**: `ticks=34`, `avg_fps=20.91`, `med_kbps=235`, `ssim_mean=0.9683`, `freeze_ratio=0.76%`, `ctrl_loss=0.0%`, `kf_reqs=0`, `tecno_pss_mb=55.08`, `link_lost=0`, `reconnecting_seen=0`.
  - **Reverse `Tecno_Sim -> S23_Sim` `HOME_WIFI_BAD` (30s)**: `ticks=33`, `avg_fps=4.27`, `med_kbps=1167`, `ssim_mean=0.9683`, `freeze_ratio=60.14%`, `ctrl_loss=8.37%`, `kf_reqs=40`, `tecno_pss_mb=50.13`, `link_lost=0`, `reconnecting_seen=0`.
  - **Note**: Real hardware (`c2.qti.avc.*` / `c2.mtk.avc.*`, physical Wi-Fi radio, physical Camera2 QR focus) remains **NOT RUN** on emulators.

---

## 5. `1.1.2` Final Optimization Verification (`versionCode = 7`)

- **Unit Tests (`./gradlew testDebugUnitTest`)**: `152` total, `152` passed, `0` failed, `0` skipped.
- **Fast 2-Emulator Check (`docs/verification/run_p11_v111_fast.py`)**:
  - **QR Connect (`S23_ShowQR -> Tecno_Scan`)**: Connected (`appVersion=1.1.2`).
  - **Forward `S23_Sim -> Tecno_Sim` `CLEAN` (30s)**: `ticks=35`, `avg_fps=17.8`, `med_kbps=217`, `ssim_mean=0.8667`, `freeze_ratio=0.02%`, `ctrl_loss=0.0%`, `kf_reqs=0`, `tecno_pss_mb=49.77`, `link_lost=0`, `reconnecting_seen=0`.
  - **Forward `S23_Sim -> Tecno_Sim` `HOME_WIFI_BAD` (30s)**: `ticks=37`, `avg_fps=17.35`, `med_kbps=1364`, `ssim_mean=0.8667`, `freeze_ratio=14.29%`, `ctrl_loss=7.41%`, `kf_reqs=55`, `tecno_pss_mb=46.19`, `link_lost=0`, `reconnecting_seen=0`.
  - **Reverse `Tecno_Sim -> S23_Sim` `CLEAN` (30s)**: `ticks=34`, `avg_fps=14.24`, `med_kbps=153`, `ssim_mean=0.9683`, `freeze_ratio=0.14%`, `ctrl_loss=0.0%`, `kf_reqs=0`, `tecno_pss_mb=55.79`, `link_lost=0`, `reconnecting_seen=0`.
  - **Reverse `Tecno_Sim -> S23_Sim` `HOME_WIFI_BAD` (30s)**: `ticks=33`, `avg_fps=17.21`, `med_kbps=1319`, `ssim_mean=0.9683`, `freeze_ratio=21.05%`, `ctrl_loss=8.26%`, `kf_reqs=30`, `tecno_pss_mb=50.55`, `link_lost=0`, `reconnecting_seen=0`.

---

## 6. `1.1.3` Manual IP & Race-Fix Verification (`versionCode = 8`)

- **Unit Tests (`./gradlew testDebugUnitTest`)**: `155` total, `155` passed, `0` failed, `0` skipped.
- **Release APK**: [`dist/TwinSync-1.1.3.apk`](file:///Users/rashedislam/Desktop/TwinSync/dist/TwinSync-1.1.3.apk) (`1,851,479 bytes`, `0` `.so` files, `0` DEX privacy/automation leaks; SHA-256 in [`dist/SHA256.txt`](file:///Users/rashedislam/Desktop/TwinSync/dist/SHA256.txt)).
