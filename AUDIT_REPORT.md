# SmartDoorCam Android — Comprehensive Technical Audit Report (Iteration 1)

**Date:** 2026-12-07  
**App Version Audited:** `v3.30.0` (`versionCode = 40`, `compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`)  
**Scope:** Full Android codebase (`android-app/app/src/main/kotlin/com/example/smartdoorcam/*.kt`, `assets/mobile_player.html`, `AndroidManifest.xml`, `build.gradle.kts`, unit tests).  
**Non-Negotiable Constraints Honored:**
1. Strict Camera Hardware Safety Protocol (Lazy OFF/Standby on launch, mandatory Top Bar End Session before exit).
2. Strict Preservation of Design Language & Color Palette (`WindowsLightPalette` & `ObsidianDarkPalette`).
3. Strict Preservation of Tuya WebRTC/MQTT signaling protocol (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`).
4. Mandatory Global RTL Skeleton/Shimmer Standard & `SmartActionDialog` / Concentric Geometry (`AGENTS.md`).

---

## 1. Architecture Overview

| Layer | Key Files | Role |
|---|---|---|
| **UI & Root State** | `MainActivity.kt` (~5,301 LOC), `SubPages.kt` (~6,123 LOC), `AppDialogs.kt`, `AppTheme.kt`, `SkeletonSystem.kt`, `AppIcons.kt` | Single-activity Jetpack Compose app (`HorizontalPager` across 5 tabs: Live, Events, Recordings, Security, Settings) + WebView hole-punch player |
| **Camera Stream Bridge** | `assets/mobile_player.html` (~1,535 LOC), `LocalTuyaBridgeServer.kt`, `DoorRepository.kt`, `SessionLifecyclePolicy.kt` | Embedded loopback HTTP server (`127.0.0.1`) serving WebRTC player & encrypted local media with HTTP 206 ranges |
| **On-Device AI & Vision** | `FaceAiEngine.kt`, `OnDeviceVisionEngine.kt`, `LocalH264VideoEncoder.kt`, `FaceSyncManager.kt` | Offline ONNX Runtime YuNet face detection + SFace 128-D recognition, ROI polygon, loitering/tamper detection, 40-frame pre-event H.264 recorder |
| **Storage & Crypto** | `LocalMediaStore.kt`, `SecurityCrypto.kt`, `SecureCredentialsStore.kt` | Hardware Keystore wrapped DEK, AES-256-GCM envelope (`SDCE1`) & seekable chunked video (`SDCV1`) encryption |
| **Background & Entry Points** | `AlertMonitorService.kt`, `SmartNotificationCenter.kt`, `DoorActionReceiver.kt`, `DoorOpenTileService.kt`, `DoorOpenWidget.kt`, `NetworkStateMonitor.kt` | Foreground alert service, BigPicture notifications, Quick Settings tile, Home widget, network observer |

---

## 2. CRITICAL Findings (P0)

### C1. Main-Thread Freeze via Unbounded Lock in `OnDeviceVisionEngine`
- **Where:** `OnDeviceVisionEngine.kt:150, 278, 306-311, 329-386, 496-877` + `MainActivity.kt:810, 863`
- **Issue:** `isRecordingActive()` acquires `synchronized(lock)` directly on `Dispatchers.Main`. Meanwhile `analyzeFrame()` holds the same `lock` during synchronous 40-frame H.264 pre-buffer encoding (~1.2–2.5s), `MediaCodec.finish()`, full-file AES-256-GCM encryption, and retention directory scans.
- **Impact:** Severe UI stutters and ANR risk during auto-recording triggers or tab transitions.

### C2. Unintended Silent Camera Auto-Start Paths (Camera Safety Violations)
- **Where:** `MainActivity.kt:798-815, 948, 1203-1218, 1479` + `assets/mobile_player.html:36, 1473-1478`
- **Issue:**
  1. Cold launch obeys Lazy Standby (`cameraMountRequested = false`), **PASS**.
  2. Leaving `LIVE` tab for >30s sets `pausedByOffTab = true` unconditionally even if camera is already terminated or paused; returning to `LIVE` then calls `window.__resumeStream()`, silently opening a new Tuya session.
  3. Changing `onDeviceAiEnabled` or incrementing `webViewRecoveryTick` remounts WebView with `autoStart = !sessionTerminatedByUser`, starting the camera in the background while on Settings.
  4. `ON_START` lifecycle can silently call `window.__resumeStream()` after backgrounding instead of enforcing strict manual user activation.

### C3. Top Bar "End Session" Control Is Undersized, Unlabeled & Ambiguous
- **Where:** `MainActivity.kt:4098-4189` (`TopAppHeaderCard`)
- **Issue:** Current `terminateMiniIcon` is a `26.dp × 19.dp` icon-only button wedged inline with status text (violating 48dp touch accessibility), lacks an Arabic label, stays rendered during skeleton loading, and does not visually distinguish `"بث نشط"` (Live Session Active) from `"متوقفة بأمان"` (Safe Standby).

### C4. Orphaned Camera P2P Session on JS Offer Timeout & Async WebView Destroy Race
- **Where:** `assets/mobile_player.html:380, 816`, `LocalTuyaBridgeServer.kt:235-251`, `MainActivity.kt:363-382, 1488-1491`, `AlertMonitorService.kt:192-199`
- **Issue:**
  - `mobile_player.html` aborts `/api/webrtc/offer` at 14s; if the server succeeds at 15s and hits broken pipe writing JSON, the opened Tuya session is never stopped.
  - `onRelease` invokes async `evaluateJavascript("__pauseStream(true)")` immediately followed by `wv.destroy()`, killing Chromium before `/api/webrtc/stop` is sent.
  - `onTaskRemoved()` waits 500ms without finalizing active local H.264 recordings or handling PC mode disconnect.

### C5. Main-Thread Keystore IPC Before `startForeground()` & Receiver ANR/BAL Risk
- **Where:** `AlertMonitorService.kt:39, 55`, `DoorActionReceiver.kt:85-120`, `DoorOpenTileService.kt:40-73`
- **Issue:** `AlertMonitorService.onStartCommand()` runs full `AppPrefs.load()` (SharedPreferences disk I/O + Keystore Binder IPC + AES decryption) on Main Thread *before* `startForeground()`. `DoorActionReceiver` lacks debounce, risks Android 14+ Background Activity Launch (BAL) blocking on `startActivity()`, and can exceed `goAsync()` 10s limit.

### C6. `LocalTuyaBridgeServer` `CallerRunsPolicy` Deadlock Risk
- **Where:** `LocalTuyaBridgeServer.kt:28-35, 72`
- **Issue:** Saturating the worker pool forces the single accept thread to execute blocking client I/O (`CallerRunsPolicy`), stalling `/api/webrtc/stop` and `/api/record/stop`.

### C7. Missing App Privacy Lock (Biometric / PIN) & `FLAG_SECURE` Protection
- **Where:** App-wide (`MainActivity.kt`, `SubPages.kt`, `AppDialogs.kt`)
- **Issue:** Anyone holding an unlocked device has unauthenticated access to physical Door Open, live camera + talkback, all faces/recordings, plaintext API token reveal, and credential export. Zero `FLAG_SECURE` protection leaves sensitive frames cached in Android Recents.

### C8. Retention Cleanup Never Runs Under Default Settings
- **Where:** `OnDeviceVisionEngine.kt:791-812` + `LocalMediaStore.kt:490-514, 867, 880`
- **Issue:** `cleanupRetention()` is gated inside the enabled-schedules loop, while default schedules ship `enabled = false` -> unbounded disk growth.

### C9. Silent DEK Overwrite Risk in `SecureCredentialsStore`
- **Where:** `SecureCredentialsStore.kt:159-168`
- **Issue:** A transient Android Keystore unwrap failure silently overwrites `KEY_WRAPPED_DEK` with a fresh key, permanently losing access to all locally encrypted faces, events, snapshots, and MP4s.

---

## 3. HIGH Severity Findings (P1)

### Performance, Memory & Threading
- **H1 — Massive ONNX Per-Frame GC Churn (~11 MB/s) & 16:9→1:1 Aspect Distortion (`FaceAiEngine.kt:120-158, 267-333`):** Allocates ~8.2 MB per frame + ~34k nested float arrays; squashes 16:9 frames into 1:1 stretching faces 1.78x vertically; `SessionOptions` unclosed; no `release()` method for `onTrimMemory`.
- **H2 — YuNet CNN Runs Before Motion Diff + Double JPEG Decode + 14,400 Polygon Checks/Frame (`OnDeviceVisionEngine.kt:397-527, 870`):** Runs 640×640 YuNet every 750ms on static doorways; decodes JPEG twice during recording; lacks `try/finally` Bitmap recycling; recomputes `pointInPolygon` 14,400× per frame instead of caching a 160×90 ROI mask.
- **H3 — Hardware `MediaCodec`/`MediaMuxer` Leaks & Fast-Forward PTS Bug (`OnDeviceVisionEngine.kt:208-217`, `LocalH264VideoEncoder.kt:80-89, 121, 194-203, 270-309`):** Manual recording opens a second hardware encoder before releasing the previous one (leaking on error); `stop()` failure skips `release()`; synthetic frame-index PTS speeds up MP4 playback 1.5x–3x; per-pixel direct `ByteBuffer.put()` slows encoding.
- **H4 — Crypto Amplification & FD Leak in `EncryptedVideoMediaDataSource` (`LocalMediaStore.kt:648-666`):** Zero chunk caching + new `Cipher.getInstance` per `readAt()` decrypts 50–100+ MB for a 2 MB MP4; `raf` leaks if header read fails.
- **H5 — `AlertMonitorService` Thread Leak, Android 15 FGS Timeout & Flash-Write Spam (`AlertMonitorService.kt:55-204`, `SmartNotificationCenter.kt:620-625`):** Uninterrupted SSE worker thread lingers 35s creating duplicate loops on toggle; spins instead of `stopSelf()` when disabled; lacks Android 15 `onTimeout()`; writes `SharedPreferences.apply()` 2,880×/day unchanged.
- **H6 — WebView `AudioContext` Leak, Stalled AI Tap & Dead Manual Recording (`mobile_player.html:264-464, 1017-1020, 1522`):** `boostAudioCtx` never suspends/closes; `/api/vision/frame` lacks timeout (can permanently lock `aiTapBusy = true`); `teardownPeer()` doesn't stop manual recording or detach `srcObject`; 2–3 JNI `onState` JSON bridges/sec drive unnecessary Compose work.
- **H7 — Compose Recomposition Storms & `MediaPreviewDialog` Race (`MainActivity.kt:433`, `SubPages.kt:448-460, 626-690, 950, 1464-1475, 2504-2515, 4989`, `SkeletonSystem.kt:143, 190-275`):**
  - `CameraRebootController.state` (5fps) collected in root `SmartDoorCamRoot` and root `SettingsPage`.
  - `MediaPreviewDialog` leaks `MediaPlayer` + `EncryptedVideoMediaDataSource` if closed during IO prep, and recomposes root dialog on every zoom/scrub tick.
  - Synchronous Main-Thread filtering/sorting on every keystroke in `EventsPage` & `RecordingsPage`.
  - `SkeletonSystem` `ShimmerClockHost` recomposes 35–40× per skeleton mount (no `derivedStateOf`), ignores `reducedMotion` in fallback transition.
- **H8 — `FaceSyncManager` & `ApiClient` Reliability (`FaceSyncManager.kt:68-334`, `ApiClient.kt:283-300, 495-524`):** Hardcoded developer LAN IPs (`192.168.100.2`, `192.168.100.28`), 7s sequential probe blocking, `>=` timestamp comparison re-encrypting every unchanged face on every sync, missing sync `Mutex`, `openConn` outside `try/catch`, unbounded `fetchBitmap()`.

### Face AI & Smart Features Gaps
- **F1 — False "Unknown Person" Alerts:** Single-frame trigger without 2-frame streak, min face size, or sharpness gate.
- **F2 — Blind Repeated-Visit Counter:** Counts unrelated passersby as the same stranger (no 128-D embedding clustering).
- **F3 — Single-Sample Enrollment & No Unknown→Known Promotion:** Cannot store multiple angles per person, edit enrolled faces, check EXIF orientation on gallery images, or enroll an unknown visitor directly from Events/Media Preview.
- **F4 — Duplicate Suspicious Events & Limited Smart Resilience:** Suspicious recording creates 2 separate events instead of patching `videoUrl`; snapshots capped at 640px; `MAX_AUTO_RETRIES = 0` disables TURN Relay fallback; no power-saving mode or unattended live-view auto-timeout.

---

## 4. Prioritized 15-Iteration Execution Plan

| Iterations | Focus | Concrete Deliverables |
|---|---|---|
| **Iter 1** | Comprehensive Audit & Baseline | `AUDIT_REPORT.md`, `PROGRESS.md`, emulator baseline build + camera safety verification + clean `logcat` |
| **Iter 2** | Main-Thread Unlock & Service Hygiene | Lock-free `OnDeviceVisionEngine` state + recorder executor + demand-driven watchdog; `AlertMonitorService` fast startup, interruptible worker, Android 15 `onTimeout`, stop flash spam; `DoorActionReceiver` fast prefs |
| **Iter 3** | ONNX AI, Vision, Encoder & Crypto Perf | `FaceAiEngine` reusable buffers + letterbox + zero-alloc tensor reads + `release()`; motion-before-YuNet + ROI mask + single JPEG decode + unconditional retention; `LocalH264VideoEncoder` real PTS + leak fixes; chunk-cached `EncryptedVideoMediaDataSource` + `RGB_565` thumbs + `onTrimMemory` |
| **Iter 4** | Bridge, WebView, Network & Sync Hardening | `LocalTuyaBridgeServer` 503 rejection + drop-oldest vision queue + orphan offer cleanup; `mobile_player.html` AudioContext close + fetch timeouts + clean teardown + reduced JNI bridge ticks; `ApiClient` & `NetworkStateMonitor` fixes; `FaceSyncManager` mutex + remove hardcoded IPs + `>` sync fix |
| **Iter 5** | Compose Zero Frame Drops & Memory Cleanup | Isolate `CameraRebootController` state; fix `MediaPreviewDialog` disposal race + zoom/scrub isolation; debounce & background-thread `EventsPage`/`RecordingsPage` filtering; optimize `SkeletonSystem`; preserve Settings/Security form drafts + per-tab scroll; clean `MainActivity` executor/WebView disposal |
| **Iter 6** | Strict Camera Safety & Top Bar End Session | Eliminate all silent auto-start/auto-resume paths; redesign Top Bar status + prominent accessible `"إنهاء الجلسة"` pill preserving exact palette; robust `onRelease` / `onTaskRemoved` flush |
| **Iter 7** | Live Standby Clarity & Dialog Polish | Enhance Live Standby & `"تشغيل الكاميرا"` prominence (same colors/design), clear session status indicator, `SmartActionDialog` `confirmBusy` shimmer & dismiss lock across delete flows |
| **Iter 8** | UX Flow, Touch Targets & Controls Ergonomics | Touch-friendly clear/action controls, `.rtlButtonShimmer` on Settings save, intuitive Slider presets replacing raw numeric floats/ints in Security Hub, clean spacing while keeping colors intact |
| **Iter 9** | Face Detection & Recognition Accuracy | 2-frame unknown streak + min-size/sharpness quality gate; distinct unknown visitor embedding clustering; multi-angle embeddings per person + top-1/top-2 margin + EXIF-aware gallery decode |
| **Iter 10** | Smart Face Management & Alert Controls | 1-tap "Enroll Unknown Visitor" from Events/Preview; Edit face (rename/role/add angle/preview); separate Known vs Unknown event filters; AI-disabled banner; per-rule toggles + alert snooze + fix known-face notification dedup |
| **Iter 11** | App Privacy Lock (Biometric/PIN) & `FLAG_SECURE` | `AppLockManager` + `AppLockOverlay` (PBKDF2 PIN + system BiometricPrompt, configurable lock timeout, exact Light/Dark palette, Frame-0 RTL); `FLAG_SECURE` Privacy Screen toggle |
| **Iter 12** | General Security & Credential Hardening | Re-auth gate on API token reveal, Cloud secrets/export & optional Door Open lock; fix `SecureCredentialsStore` silent DEK overwrite + lock + key zeroing; `DoorActionReceiver` BAL/debounce + `DoorOpenTileService` parity + HTTPS endpoint validation |
| **Iter 13** | Smart Snapshots & Unified Event Timeline | Native HD quick snapshots (up to 1280px) + `/api/snapshot` freshness guard; unified suspicious event `videoUrl` patching (zero duplicates); automatic active-session snapshot on unknown/suspicious alert + daily security summary bar |
| **Iter 14** | Smart Reconnect & Power-Saving Mode | Safe 1-retry transient ICE recovery + optional 4G/TURN Relay mode toggle (strictly 0 retry on `close_reason=100` & never auto-starts); Wi-Fi↔4G handoff alert; Power-Saving Mode (adaptive AI FPS + battery/thermal awareness + unattended Live Session Auto-Timeout with countdown) |
| **Iter 15** | Final Clean Build, Stability Audit & Verification | Full code review, clean unused code, unit tests + clean `installDebug`, full end-to-end emulator stability & camera safety verification (`logcat`, `meminfo`, threads), final report in `PROGRESS.md` |
