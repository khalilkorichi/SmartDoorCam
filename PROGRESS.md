# SmartDoorCam Android — 15-Iteration Autonomous Engineering Progress

**Baseline Commit:** `3ef320c` (`chore: baseline before 15-iteration autonomous Android improvement loop`)  
**Strict Rules Active:**
- **Camera Hardware Safety Protocol:** Strictly OFF/Standby on launch (`No Auto-Start`); mandatory Top Bar End Session before exit in every test.
- **Design & Color Preservation:** Keep exact `WindowsLightPalette` & `ObsidianDarkPalette` and visual language intact.
- **Protocol Guardrail:** Keep `TuyaWebRtcMqttManager.kt` & `TuyaCloudClient.kt` signaling logic intact.
- **AGENTS.md UI Standard:** RTL shimmer skeletons, `.rtlButtonShimmer(busy)`, `SmartActionDialog`, zero emojis, concentric radii.

---

## Iteration 1 — Comprehensive Audit, Architecture Diagnosis & Baseline Verification
- **Status:** `DONE`
- **Goal:** Audit entire Android codebase for memory leaks, main-thread blocking, Compose recomposition storms, camera safety gaps, face AI bottlenecks, and security gaps; write `AUDIT_REPORT.md` and `PROGRESS.md`; verify clean baseline build, emulator launch (camera strictly OFF), and clean `logcat`.
- **Completed Analysis:**
  - Deep-audited all 26 Kotlin source files, `mobile_player.html`, `AndroidManifest.xml`, `build.gradle.kts`, and unit tests.
  - Documented 9 CRITICAL (P0), 8 HIGH (P1) performance/memory/UI findings, 4 Face AI/smart feature gaps, and full 15-iteration roadmap in `AUDIT_REPORT.md`.
- **Emulator Verification (`emulator-5556`, Android 15 SDK 35 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL`, installed `app-x86_64-debug.apk`.
  - Cold launch: `1682ms`. UI dump verified `"تشغيل الكاميرا"` standby screen on entry (Camera strictly OFF — No Auto-Start).
  - Observed Top Bar `"إنهاء جلسة الكاميرا"` icon is only `35x35px` unlabeled (confirmed audit finding C3 for Iteration 6 redesign).
  - `adb logcat -d --pid=<app> *:E`: Zero app crashes or exceptions.
  - App stopped cleanly while camera remained OFF.
- **Next Step:** Iteration 2 — Eliminate Main-Thread lock blocking (`OnDeviceVisionEngine`), fix Keystore IPC before `startForeground()` (`AlertMonitorService`, `DoorActionReceiver`, `DoorOpenTileService`), eliminate FGS thread leaks / Android 15 timeout crashes, and stop `NightWatchTransitionTracker` flash-write spam.

---

## Iteration 2 — Main-Thread Lock Elimination & Background Service/Receiver Hardening
- **Status:** `DONE`
- **Goal:** Eliminate all Main-Thread lock contention (`OnDeviceVisionEngine`), remove Keystore Binder IPC before `startForeground()` / inside receivers, fix `AlertMonitorService` thread leaks & Android 15 FGS timeout crash, and eliminate `NightWatchTransitionTracker` flash-write spam.
- **Code Changes:**
  - `OnDeviceVisionEngine.kt`: Lock-free `AtomicBoolean` for `isRecordingActive()`; decoupled H.264 frame encoding, 40-frame pre-buffer flush, `finalizeDetachedRecording`, and retention cleanup from `synchronized(lock)` using `encoderWriteLock` + dedicated daemon `recorderIoExecutor`; demand-driven `wait()/notifyAll()` watchdog (0 idle wakeups); fixed `startManualRecording` double-encoder & leak on error; double-checked `init()`; added `onStreamStopped()`.
  - `AlertMonitorService.kt`: Switched pre-`startForeground()` read to `AppPrefs.loadFastUiOnly()`; upgraded to `ServiceCompat.startForeground(..., FOREGROUND_SERVICE_TYPE_DATA_SYNC)`; auto-`stopSelf()` when `!alertsEnabled`; tracked worker `Thread` + active SSE `HttpURLConnection` for instant cancellation on `onDestroy()`; added Android 15 `onTimeout()` handler; hardened `onTaskRemoved()` with `onStreamStopped()` + non-silent `TuyaWebRtcMqttManager.stopAll(silent = false)` + PC-mode stop (900ms join).
  - `ApiClient.kt`: Synchronized `AppPrefs.load()`/`save()` via `prefsLock`; added `onConnOpened` hook to `DoorApiClient.listenSseBlocking`.
  - `SmartNotificationCenter.kt`: Persisted `NightWatchTransitionTracker` prefs only when state actually changes (eliminates ~2,880 daily flash writes).
  - `DoorActionReceiver.kt` & `DoorOpenTileService.kt`: Used `loadFastUiOnly()` on Main Thread, hydrating full `AppPrefs.load()` inside daemon background worker threads.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL`, installed cleanly.
  - Cold launch: `1644ms`. Verified `STANDBY_VERIFIED_NO_AUTOSTART: True` (Camera strictly OFF).
  - Exercised tab navigation (Events -> Live) with zero crashes and clean `logcat *:E`.
- **Next Step:** Iteration 3 — Eliminate ~11 MB/s ONNX GC churn & aspect distortion (`FaceAiEngine`), motion-before-YuNet gating + cached ROI mask + unconditional hourly retention (`OnDeviceVisionEngine`), real monotonic PTS & codec leak fixes (`LocalH264VideoEncoder`), and chunk-cached video decryption + `RGB_565` thumbnails + `onTrimMemory` (`SecurityCrypto` & `LocalMediaStore`).

---

## Iteration 3 — Zero-Churn ONNX Face AI, Motion-Gated Vision, H.264 Encoder & Crypto Cache
- **Status:** `DONE`
- **Goal:** Eliminate per-frame ~8.2 MB ONNX allocations and 16:9→1:1 face stretch distortion, gate YuNet behind <1ms cached-mask ROI motion check, eliminate double JPEG decode & codec/muxer leaks, fix fast-forward video PTS, add chunk-cached video decryption + `RGB_565` thumbnails + `onTrimMemory`, and ensure disk retention runs unconditionally.
- **Code Changes:**
  - `FaceAiEngine.kt`: Pre-allocated reusable 640×640 `detBitmap`/`detPixels`/direct `FloatBuffer` and 112×112 `recPixels`/direct `FloatBuffer`; top-left aspect-ratio-preserving letterbox (eliminates 1.78× vertical face distortion); zero-allocation direct `OnnxTensor.floatBuffer` parsing; `SessionOptions.use {}`; added `release()` reclaiming native ONNX sessions & buffers; `try/finally` bitmap recycling.
  - `OnDeviceVisionEngine.kt`: Migrated to `ReentrantLock` + `Condition` (zero Kotlin warnings); cached 160×90 ROI boolean mask (eliminates 14,400 `pointInPolygon` calls/frame); motion-before-YuNet gating (throttles static doorways to 3.2s intervals, saving ~75% CPU/battery); reused decoded `Bitmap` directly in `writeBitmapFrame(bmp)` (single JPEG decode); moved `cleanupRetention()` outside schedule loop (runs hourly even when schedules are disabled).
  - `LocalH264VideoEncoder.kt`: Removed Context field retention; made `frameIndex` `@Volatile`; assigned `codec` before `MediaMuxer` creation; independent `runCatching` on `stop()`/`release()`; real monotonic `SystemClock.elapsedRealtimeNanos()` PTS (1.0x authentic playback speed); bulk row-buffer YUV420 writes; expanded EOS drain limit.
  - `SecurityCrypto.kt` & `LocalMediaStore.kt`: Reusable `Cipher` + 2-slot LRU 64 KB chunk cache in `EncryptedVideoMediaDataSource` with safe constructor FD cleanup; `RGB_565` thumbnails with height-aware sampling & size-keyed cache; `trimMemory()` wired from `MainActivity.onTrimMemory()`; cache & title purge in `cleanupRetention()`/`markFaceDeleted()`; orphaned `IS_PENDING` MediaStore cleanup in `exportToGallery()`; automatic stale `share_tmp/` cleanup; unique temp file names in `writeEncryptedBytes()`.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL`.
  - Cold launch improved to `1470ms` (down from `1682ms`).
  - `STANDBY_VERIFIED_NO_AUTOSTART: True`, navigated Recordings -> Security -> Live cleanly.
  - Memory footprint (`dumpsys meminfo`): `TOTAL PSS: 105 MB` (Native Heap 13.3 MB, Dalvik Heap 11.2 MB).
  - `adb logcat -d --pid=<app> *:E`: Zero app crashes or exceptions.
- **Next Step:** Iteration 4 — Harden `LocalTuyaBridgeServer` (503 rejection, vision drop-oldest guard, orphan offer cleanup, single SDCV1 header open), `mobile_player.html` (AudioContext close, fetch timeouts, clean teardown, reduced JNI ticks), `ApiClient` (safe `openConn`, bounded bitmap reads), `FaceSyncManager` (Mutex, remove hardcoded LAN IPs, stop unchanged re-encryption), and `NetworkStateMonitor` (`registerDefaultNetworkCallback`).

---

## Iteration 4 — Bridge Server, WebView Player, Network & Face Sync Hardening
- **Status:** `DONE`
- **Goal:** Eliminate bridge accept-loop deadlocks, orphaned P2P camera slots on slow offer timeouts, WebView `AudioContext` / video-track / AI-tap leaks, uncaught `ApiClient` URL exceptions, redundant face re-encryption, and hardcoded developer LAN IPs.
- **Code Changes:**
  - `LocalTuyaBridgeServer.kt`: Replaced `CallerRunsPolicy` with daemon `ThreadPoolExecutor` + `AbortPolicy` returning `503 Service Unavailable` immediately; added `visionFrameBusy` drop-overlapping guard on `/api/vision/frame`; wrapped `/api/webrtc/offer` response in `try/catch(IOException)` calling `TuyaWebRtcMqttManager.stopSession(ans.sessionId, silent = false)` if client aborted; triggered `OnDeviceVisionEngine.onStreamStopped()` on `/api/webrtc/stop` & `/api/webrtc/flush`; rejected truncated bodies (`readTotal < contentLen`); tightened `isAllowedLocalHost` against blank `Host`; read SDCV1 header once per Range request.
  - `assets/mobile_player.html`: Extended `/api/webrtc/offer` timeout to `22s` (matching Kotlin handshake deadline); suspended/closed `boostAudioCtx` in `detachBoostGraph(closeCtx)`; added 5s `AbortController` timeout on `/api/vision/frame`; enhanced `teardownPeer()` to stop active manual recording, stop remote stream tracks, clear `v.srcObject`/`onpause`/`onstalled`; guarded duplicate `startStatsWatchdog` init; eliminated 1Hz JNI bridge tick spam while stats watchdog is active.
  - `ApiClient.kt`: Moved `openConn()` inside `try/catch` in `requestJsonSync()`; enforced bounded byte limits (`4–6 MB`) across `requestJsonSync`, `fetchLiveFrame`, and `fetchBitmap` using `decodeSampledBitmap`.
  - `FaceSyncManager.kt`: Added `Mutex` guard on `syncWithPcOnLan()`; removed hardcoded developer LAN IPs (`192.168.100.2`, `192.168.100.28`) and reduced ping timeout to `900ms`; fixed `incoming.updatedAt > existing.updatedAt` (stops unchanged face re-encryption on every sync) + `invalidateThumb` + downsampled fallback bitmap decode; switched raw LAN fallback to `HTTP/1.0`.
  - `NetworkStateMonitor.kt`: Synchronized `start()`, switched to `registerDefaultNetworkCallback()`, wrapped listener dispatch in `runCatching {}`.
  - Cleaned up the 2 minor Kotlin compiler warnings from Iteration 3 (`LocalMediaStore`, `OnDeviceVisionEngine`).
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch dropped further to `1156ms` (down from `1682ms` baseline -> **31% faster**).
  - `STANDBY_VERIFIED_NO_AUTOSTART: True`; exercised Security -> Settings -> Live cleanly.
  - `adb logcat -d --pid=<app> *:E`: Zero app crashes or exceptions.
- **Next Step:** Iteration 5 — Eliminate Compose recomposition storms (`SkeletonSystem`, `MediaPreviewDialog` async leak + zoom/scrub isolation, debounced background filtering in `EventsPage`/`RecordingsPage`, isolate `CameraRebootController` collection, preserve unsaved Settings/Security form drafts, per-tab Settings scroll reset).

---

## Iteration 5 — Compose Recomposition Elimination & Zero Frame Drops
- **Status:** `DONE`
- **Goal:** Eliminate per-frame Compose recomposition storms, fix `MediaPreviewDialog` async MediaPlayer/Surface leak, move Events/Recordings filtering off Main Thread with search debounce, optimize `SkeletonSystem`, preserve unsaved Settings/Security form drafts across 60s polls, and add clean per-tab scroll reset.
- **Code Changes:**
  - `SkeletonSystem.kt`: Gated `ShimmerClockHost` with `derivedStateOf { controller.isRunning }` (1 transition instead of 36+ recompositions on skeleton mount); hoisted gradient color lists out of draw phase; honored system `reducedMotion` even in standalone dialog fallback.
  - `SubPages.kt`:
    - `MediaPreviewDialog`: Fixed async `openVideoPlaybackSource` race with `AtomicBoolean` disposal guard + cancellable `videoPrepJob` (closes `EncryptedVideoMediaDataSource` / releases `MediaPlayer` immediately if dismissed mid-IO); extracted isolated `MediaPreviewZoomOverlay` (`derivedStateOf`) & `MediaPreviewVideoControlsBar` so 60/120fps pinch-zoom and 7fps scrub ticks NEVER recompose the dialog or `TextureView`; memoized `asImageBitmap()`.
    - `MediaThumbnail`: Moved API 26–30 software blur off Main Thread with `DisposableEffect` bitmap recycling + memoized `asImageBitmap()`.
    - `EventsPage` & `RecordingsPage`: Added 180ms search debounce, stabilized hourly time-filter key when `DateRangeFilter.ALL`, offloaded filtering/sorting of large lists (`> 60` items) to `Dispatchers.Default` via `produceState`, and memoized `allFilteredSelected`.
    - `SettingsPage` & `SuspiciousRulesPage`: Extracted isolated `SettingsPowerRebootCard` collecting `CameraRebootController.state` locally (eliminates 125 full-page recompositions during 25s reboot); added `rulesDirty` / `doorCloseDirty` flags so 60s background polls never wipe unsaved edits; added per-tab Settings scroll-to-top reset.
  - `RecordingsEngine.kt`: Hoisted `WHITESPACE_REGEX` constant out of `sanitizeCustomTitle`.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1351ms`, `STANDBY_VERIFIED_NO_AUTOSTART: True`.
  - Traversed all 5 tabs (Events -> Recordings -> Security -> Settings -> Live) smoothly.
  - `adb logcat -d --pid=<app> *:E`: Zero app crashes or exceptions.
- **Next Step:** Iteration 6 — Enforce strict Camera Hardware Safety Protocol (eliminate all silent off-tab/remount/foreground auto-start paths, fix WebView `onRelease` native disconnect) and redesign Top Bar Session Status & prominent accessible `"إنهاء الجلسة"` safety button preserving exact colors & visual language.

---

## Iteration 6 — Strict Camera Hardware Safety Protocol & Prominent Top Bar End Session Button
- **Status:** `DONE`
- **Goal:** Eliminate all unintended silent camera auto-start/auto-resume paths, unmount WebView cleanly on termination/backgrounding, and upgrade Top Bar session status + End Session button to be visually prominent and accessible while preserving the exact design language and color palette.
- **Code Changes:**
  - `MainActivity.kt`:
    - **Zero Silent Auto-Start/Auto-Resume:** Gated off-tab pause/resume (`pausedByOffTab`) strictly on `latestCameraSessionActive && !latestSessionTerminatedByUser && !latestPlayerPaused`; gated WebView remount `autoStart` strictly on `!sessionTerminatedByUser && !playerState.paused && activePage == AppPage.LIVE && cameraMountRequested`; on `ON_STOP` `IMMEDIATE_DISCONNECT`, cleanly disconnects AND returns to Safe Standby (`cameraMountRequested = false`) so foregrounding (`ON_START`) never wakes the camera behind the user's back.
    - **Clean Full Teardown:** Upgraded `terminateSessionImmediately()` to clear `pausedByOffTab`/`pausedByLifecycle`/`keepSessionAlive`/`isFullscreen`, invoke `OnDeviceVisionEngine.onStreamStopped()` + `DoorRepository.terminateActiveSession(..., forceDisconnect = true)`, reset `MobilePlayerState` to Safe Standby, and unmount Chromium WebView (`cameraMountRequested = false`). Hardened `WebView.onRelease` with native disconnect + `stopLoading()` + `removeJavascriptInterface` + `loadUrl("about:blank")` + `onPause()` + `destroy()`.
    - **Prominent Top Bar Safety Row (`TopAppHeaderCard`):** Preserved exact `AppPalette` colors & rounded card styling; replaced the tiny `26×19dp` icon-only button with a dedicated Camera Safety strip showing a clear session status pill (`"الكاميرا متوقفة بأمان"` vs `"جلسة الكاميرا نشطة"`) paired with a prominent, labeled `"إنهاء الجلسة"` safety pill button (`>= 36dp` tall, solid `dangerRed` when active, calm outlined `dangerRed` when standby, `.rtlButtonShimmer(isTerminatingSession)`).
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1325ms`. Verified `STANDBY_NO_AUTOSTART: True` and `SAFE_STATUS_LABEL: True`.
  - Verified Top Bar `"إنهاء الجلسة"` pill bounds `[108,365][266,437]` (clearly visible & accessible) and tapped `(187, 401)` cleanly before closing.
  - `adb logcat -d --pid=<app> *:E`: Zero app crashes or exceptions.
- **Next Step:** Iteration 7 — Refine Live Standby card clarity (explicit safe standby subtitle & prominent `"تشغيل الكاميرا"` CTA in exact palette) + enforce `SmartActionDialog` `confirmBusy` dismiss-lock & busy shimmer across single-item delete flows.

---

## Iteration 7 — Live Standby Clarity & Dialog Busy-State Hardening
- **Status:** `DONE`
- **Goal:** Declutter the Standby camera stage, communicate safe hardware standby clearly, tighten Top Bar vertical density so more timeline content fits cleanly above the floating dock, and harden `SmartActionDialog` + single-item delete/toggle flows with `confirmBusy` shimmer & dismiss lock.
- **Code Changes:**
  - `MainActivity.kt`: Hid dashed ROI overlay during Safe Standby unless `roiEditing == true`; added explicit safe standby caption `"وضع الاستعداد الآمن — البث متوقف لحماية الكاميرا"` under `"تشغيل الكاميرا"`; refined Top Bar safety row spacing for optimal above-the-fold balance while keeping exact palette colors.
  - `AppDialogs.kt`: Locked outside-tap, Back-press, and cancel button dismissal inside `SmartActionDialog` whenever `confirmBusy == true`.
  - `SubPages.kt`: Wired `confirmBusy` + async `.rtlButtonShimmer` into single-item delete `SmartActionDialog`s (`MediaPreviewDialog`, `FacesPage`, `SchedulesPage`); guarded `SchedulesPage` switch toggles with `togglingScheduleId` to prevent concurrent save races.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL`.
  - Verified `STANDBY: True | SAFE_CAPTION: True`, visually checked `iter7_standby.png`, tapped Top Bar `"إنهاء الجلسة"` cleanly, zero app errors in `logcat *:E`.
- **Next Step:** Iteration 8 — Polish UX ergonomics & touch targets preserving exact visual palette (accessible calendar-clear target in `LibrarySearchAndCalendarBar`, `.rtlButtonShimmer` on Settings save connection button, intuitive Arabic sensitivity presets replacing raw float `0.36` & raw int `16` in Security Hub + configurable `repeated_window_minutes`).

---

## Iteration 8 — UX Ergonomics, Touch Targets & Concentric Segmented Bars
- **Status:** `DONE`
- **Goal:** Improve form ergonomics, eliminate technical numeric jargon in Security Hub, upgrade small touch targets, enforce exact `20/8/12` concentric padding on segmented tab bars, and add async `.rtlButtonShimmer` on Settings Save Connection — strictly preserving the approved color palette and design language.
- **Code Changes:**
  - `SubPages.kt`:
    - `LibrarySearchAndCalendarBar`: Upgraded calendar-clear control from tiny `14dp` icon to an accessible `28dp` circular button surface.
    - `SecurityHubPage` & `SettingsPage`: Applied exact `20.dp` outer / `8.dp` inset / `12.dp` inner concentric radii on segmented tab bars.
    - `SecurityPage` (`SuspiciousRulesPage`): Replaced raw float `"0.36"` and raw luma int `"16"` inputs with clean Arabic 3-preset selectors (`مرنة / متوازنة / صارمة` for Face Recognition; `منخفضة / متوسطة / عالية` for Lens Tamper) and surfaced `"نافذة التكرار (دقيقة)"`.
    - `SettingsPage`: Added async `.rtlButtonShimmer(busy = savingConn)` on `"حفظ إعدادات الاتصال"`.
    - Cleaned up redundant Elvis warning in `SchedulesPage`.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1383ms`, `STANDBY_NO_AUTOSTART: True`. Visited Security Hub & Settings, visually verified `iter8_security.png`, tapped Top Bar `"إنهاء الجلسة"` before stopping, zero app errors in `logcat *:E`.
- **Next Step:** Iteration 9 — Upgrade Face Detection & Recognition Engine (multi-sample embeddings up to 5 angles/person, top-1 vs top-2 margin check, 2-frame consecutive unknown streak + min-size/sharpness quality gate, 128-D unknown visitor identity clustering, and EXIF-aware gallery face decode).

---

## Iteration 9 — Face Detection & Recognition Accuracy Upgrade
- **Status:** `DONE`
- **Goal:** Eliminate false "Unknown Person" alerts from blurry frames, distinguish distinct unknown visitors via 128-D embedding clustering, support multi-angle embeddings per person (up to 5 samples), enforce top-1 vs top-2 identity margin checks, and fix rotated gallery selfie enrollment via EXIF orientation handling.
- **Code Changes:**
  - `LocalMediaStore.kt` & `ApiClient.kt`: Extended `LocalFaceRecord` with backward-compatible `extraEmbeddings` (`extra_embeddings` JSON array), added `updateFaceMetadata()` and `appendFaceEmbedding()`, exposed `sampleCount` on `FaceItem`.
  - `FaceAiEngine.kt`: Upgraded `matchEmbeddingDetailed()` to score across primary + extra angle embeddings and compute top-1 vs top-2 `margin`; added fast `<0.2ms` `computeLaplacianSharpness()` blur detector; added size (`>=42px`) & sharpness (`>=16`) gates with Arabic guidance in `enrollFromBitmap()`; added `addAngleSampleFromBitmap()` and EXIF-aware `decodeBitmapWithExif()`.
  - `OnDeviceVisionEngine.kt`: Enforced 2-frame consecutive quality-gated unknown streak (`unknownConsecutiveStreak >= 2`, min `40px` face & sharpness `>=14`) before firing `face_unknown` alerts; upgraded repeated-visit counter to cluster unknown visitors by 128-D SFace cosine similarity `>= 0.34`; applied top-1 vs top-2 identity margin guard.
  - `DoorRepository.kt` & `SubPages.kt`: Added `updateFaceMetadata()`, `addFaceAngleSample()`, `enrollFaceFromMediaUrl()`, and wired `decodeBitmapWithExif` into `FacesPage` gallery picker.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Verified `STANDBY_NO_AUTOSTART: True`, visited Security/Faces tab cleanly, tapped Top Bar `"إنهاء الجلسة"`, zero app errors in `logcat *:E`.
- **Next Step:** Iteration 10 — Build Smart Face Management & Alert Controls (1-tap "Enroll Unknown Visitor" from Events, Edit Face + Add Angle sample + Role filter + AI-disabled banner in `FacesPage`, separate `face_unknown`/`face_known` event filters, Alert Snooze 15m/1h, and fix known-face notification dedup key).

---

## Iteration 10 — Smart Face Management UX, Unknown→Known Promotion & Alert Controls
- **Status:** `DONE`
- **Goal:** Enable 1-tap unknown visitor enrollment from Events, full face editing & multi-angle sample attachment in Security Hub, separate Known vs Unknown event filters, temporary non-critical Alert Snooze, and fix legacy SSE known-face notification deduplication.
- **Code Changes:**
  - `EventsEngine.kt`: Added separate `"face_unknown"` and `"face_known"` category filters alongside backward-compatible `"face"`.
  - `SmartNotificationCenter.kt`: Added `AlertSnoozeManager` (15m/1h snooze muting non-critical motion/known-face alerts while preserving critical doorbell/suspicious alerts); fixed known-face notification dedup key to resolve person name fallback from event title/spec when `personName` is blank.
  - `SubPages.kt`:
    - `EventsPage`: Added `"مجهولون"` and `"معروفون"` filter pills with counts; added 1-tap `"حفظ كوجه معروف"` button on `face_unknown` cards opening a `SmartActionDialog` with snapshot preview, name/role selection, and `confirmBusy` shimmer.
    - `FacesPage`: Added AI-disabled warning banner when `!onDeviceAiEnabled`; added Role filter pills (`الكل / عائلة / موثوق / ضيف`); displayed multi-angle badge (`"${f.sampleCount} زوايا"`); added Edit Face dialog (`AppIcons.Edit`) to rename, change role, or attach extra photo angles (`addAnglePicker`).
    - `SecurityPage`: Added quick Alert Snooze card (`15 دقيقة` / `ساعة واحدة` / `إلغاء الكتم`) with live remaining time indicator.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1392ms`, verified `STANDBY: True | UNKNOWN_FILTER_VISIBLE: True`, visited Events & Security tabs, tapped Top Bar `"إنهاء الجلسة"`, zero app errors in `logcat *:E`.
- **Next Step:** Iteration 11 — Build Biometric / PBKDF2 PIN App Privacy Lock (`AppLockManager.kt` + `AppLockOverlay` + `AppLockSettingsCard`) and `FLAG_SECURE` Privacy Screen protecting Recents thumbnails & screen capture.

---

## Iteration 11 — Biometric / PBKDF2 PIN App Privacy Lock & `FLAG_SECURE` Privacy Screen
- **Status:** `DONE`
- **Goal:** Protect live camera stream, door controls, snapshots, and credentials with an optional native Biometric / PBKDF2-HMAC-SHA256 PIN App Lock (supporting instant/30s/1m/5m background timeouts and 5-attempt/30s brute-force lockout) plus a reactive `FLAG_SECURE` Privacy Screen blocking screenshots & Recents thumbnail previews.
- **Code Changes:**
  - Created `AppLockManager.kt`:
    - `AppLockManager` singleton using 120,000-iteration PBKDF2-HMAC-SHA256 + 16-byte random salt + constant-time `MessageDigest.isEqual` verification + 5-attempt/30s exponential lockout + native Android `BiometricPrompt` (API 28+, `BIOMETRIC_STRONG | BIOMETRIC_WEAK | DEVICE_CREDENTIAL`).
    - `AppLockOverlay`: Fullscreen Frame-0 RTL lock gate honoring exact `WindowsLightPalette` / `ObsidianDarkPalette`, numeric keypad, PIN dot indicators, biometric trigger, and lockout feedback.
    - `ReAuthGateDialog`: Reusable step-up authentication dialog (`SmartActionDialog` styling) ready for sensitive credential/door actions.
    - `AppLockSettingsCard`: Clean Settings UI for toggling App Lock, biometric unlock, lock timeout (`فوري / 30ث / 1د / 5د`), door/secrets re-auth policies, changing PIN, and toggling `FLAG_SECURE` screen privacy.
  - `AndroidManifest.xml`: Added `android.permission.USE_BIOMETRIC`.
  - `MainActivity.kt`: Initialized `AppLockManager`, bound reactive `WindowManager.LayoutParams.FLAG_SECURE` (`privacyScreenSecure || isLocked`), wired `onStart()`/`onStop()` background timeout lock hooks, and mounted `AppLockOverlay` over `SmartDoorCamRoot`.
  - `SubPages.kt`: Made `SettingsSectionCard` & `SettingSwitchRow` `internal` and mounted `AppLockSettingsCard` at top of `SettingsTab.DOOR`.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1369ms` / `1473ms`; verified `الكاميرا متوقفة بأمان` (No Auto-Start); visually verified `iter11_applock.png` on Settings → `"الباب"` confirming native RTL, exact theme palette, concentric segmented bar, and `AppLockSettingsCard`; explicitly tapped Top Bar `"إنهاء الجلسة"` (`187,386`) before stopping; zero app errors in `logcat *:E`.
- **Next Step:** Iteration 12 — General security hardening: wire `ReAuthGateDialog` into sensitive actions (door unlock, token reveal, Tuya Cloud edit, encrypted transfer export), enforce `https://` validation on Tuya endpoint, fix `SecureCredentialsStore` DEK overwrite & token lock, and harden `DoorActionReceiver` & `DoorOpenTileService` against rapid double-tap and Android 14+ BAL silent failures.

---

## Iteration 12 — General Security, Re-Auth Gates & Credential/Door Hardening
- **Status:** `DONE`
- **Goal:** Wire step-up Biometric/PIN re-authentication into sensitive actions, eliminate Keystore DEK silent-overwrite risk, enforce HTTPS validation on Cloud endpoints, and harden external door unlock triggers against rapid double-taps and Android 14+ Background Activity Launch (BAL) suppression.
- **Code Changes:**
  - `SecureCredentialsStore.kt`:
    - Prevented silent overwrite of existing non-blank `KEY_WRAPPED_DEK` on transient Android Keystore unwrap failure (retries once and throws `IllegalStateException` instead of silently regenerating and bricking encrypted recordings/faces).
    - Zeroed temporary raw DEK byte arrays immediately after `SecretKeySpec` creation; added dedicated `tokenLock` synchronizing `saveApiToken()`/`loadApiToken()`.
  - `DoorActionReceiver.kt` & `DoorOpenTileService.kt`:
    - Added `DoorSecurityGate.REASON_APP_LOCK` so Widgets, Quick Settings Tiles, and Notifications can NEVER bypass App Lock's `requireAuthForDoorOpen` policy.
    - Added atomic in-flight + 2.5s cooldown guard (`tryAcquireDoorCommand()`/`releaseDoorCommand()`) across Receiver, Tile, and In-App door triggers.
    - Added `postBalSafeConfirmNotification()` fallback in `DoorActionReceiver` so Android 14/15 BAL rules never silently drop door confirmation prompts.
    - Added `door_open` notification dispatch parity in `DoorOpenTileService`.
  - `MainActivity.kt` & `SubPages.kt`:
    - Wired `ReAuthGateDialog` before revealing PC API token, editing Tuya Cloud credentials, exporting PIN-encrypted settings/face bundles, and triggering physical door unlock when enabled in App Lock settings.
    - Enforced strict `https://` validation on `tEndpoint` before saving Tuya Cloud settings.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1464ms`, `SAFE_STANDBY_LAUNCH=True`, `CLOUD_TAB_OK=True`, explicitly tapped Top Bar `"إنهاء الجلسة"` (`187,386`), `LOGCAT_APP_ERRS=0`.
- **Next Step:** Iteration 13 — Upgrade Quick Snapshots to crisp HD resolution (`<= 1280px`) with server freshness guard (`ageMs <= 10s`), unify suspicious auto-recording events by patching `videoUrl` onto the original event instead of creating duplicates, and add an interactive Daily Security Summary Strip at the top of `EventsPage`.

---

## Iteration 13 — Crisp HD Quick Snapshots & Unified Smart Security Timeline
- **Status:** `DONE`
- **Goal:** Upgrade user Quick Snapshots from 640px to crisp native HD (up to 1280px) via a single atomic request without colliding with AI tap or active H.264 recording, enforce frame freshness on `/api/snapshot`, eliminate duplicate suspicious timeline entries by patching finalized video URLs onto the original event, and add an interactive Today summary bar in `EventsPage`.
- **Code Changes:**
  - `assets/mobile_player.html` & `LocalTuyaBridgeServer.kt`:
    - Added `captureHdSnapshotBlob()` capturing up to `1280px` native video width at `0.90` JPEG quality (preserving active live color grading) and sending it directly in one atomic `POST /api/snapshot` call (zero collision with `/api/record/frame` or 640px H.264 encoder).
    - Updated `POST /api/snapshot` to accept direct HD JPEG uploads and enforce a `10s` freshness guard on cached fallback frames so standby/closed streams never save stale images.
  - `LocalMediaStore.kt` & `OnDeviceVisionEngine.kt`:
    - Added `LocalMediaStore.patchEventVideoUrl(ctx, eventId, videoUrl, updatedDetails)` under `ioLock`.
    - Wired all 4 suspicious rules (Loitering, Night Watch, Repeated Unknown Visits, Lens Tamper) to pass `targetEventId = initialEv.id` into `PendingVideoEvent`, so `finalizeDetachedRecording()` patches the encrypted MP4 directly onto the original suspicious event instead of duplicating it.
  - `SubPages.kt` (`EventsPage`):
    - Added compact tappable **Daily Security Summary Strip** (`مشبوه اليوم`, `مجهول اليوم`, `معروف اليوم`, `الباب اليوم`) above Search/Calendar using exact `AppPalette` accents; tapping filters immediately to Today + Category and tapping again resets.
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1433ms`, `SAFE_STANDBY_LAUNCH=True`, `EVENTS_SUMMARY_VISIBLE=True`, visually verified `iter13_events.png`, explicitly tapped Top Bar `"إنهاء الجلسة"` (`187,386`), `LOGCAT_APP_ERRS=0`.
- **Next Step:** Iteration 14 — Smart Network Resilience & Power-Saving Mode (`powerSaveMode`, `autoDisconnectMinutes` unattended live session auto-safe-disconnect, `preferTurnRelay` 4G/CGNAT relay toggle, safe single-attempt mid-stream Smart Reconnect, Wi-Fi↔4G handoff alert during live stream, and Power/Network settings card in `SettingsTab.POWER`).

---

## Iteration 14 — Smart Network Resilience, Power-Saving Mode & Unattended Session Auto-Timeout
- **Status:** `DONE`
- **Goal:** Add Power-Saving Mode reducing idle CNN/AI battery & thermal usage, protect camera hardware with unattended live-session auto-disconnect (`5 / 10 / 15 min`), enable immediate 4G/5G CGNAT TURN Relay mode, add hardware-safe single-retry mid-stream Smart Reconnect, and surface smooth Wi-Fi↔4G handoff alerts during active streams.
- **Code Changes:**
  - `ApiClient.kt`: Added persistent `powerSaveMode`, `autoDisconnectMinutes`, and `preferTurnRelay` fields to `ServerConfig` and `AppPrefs` (`loadFastUiOnly`, `load`, `save`).
  - `OnDeviceVisionEngine.kt`: Added `setPowerSaveMode(enabled)` and Android `PowerManager.isPowerSaveMode` awareness, increasing static-scene YuNet throttle from `3.2s` to `8.0s` when power saving is active.
  - `assets/mobile_player.html`:
    - Wired `preferRelay` (`iceTransportPolicy: 'relay'`) and `powerSave` (`1500ms` vs `750ms` AI tap interval) from `window.__SDC_CONFIG__` plus live runtime setters (`__setPreferRelay`, `__setPowerSave`).
    - Implemented hardware-safe **Smart Reconnect** (`MAX_MIDSTREAM_RETRIES = 1`): strictly **0 retries** on initial failures, standby, user stops, or `close_reason === 100` (never hammers Tuya slots!), while allowing at most 1 automatic TURN-relay recovery after `8s` if an already-playing stream drops mid-session.
  - `MainActivity.kt`:
    - Synced `powerSaveMode` / `preferTurnRelay` to `OnDeviceVisionEngine` and WebView; added unattended Live Session auto-disconnect coroutine (`autoDisconnectMinutes` with 30s warning toast + automatic `terminateSessionImmediately()`); wired `NetworkStateMonitor.onNetworkChanged` handoff toast strictly during active sessions (never auto-starts in Standby).
  - `SubPages.kt`: Mounted `"توفير الطاقة والشبكة الذكية"` card inside `SettingsTab.POWER` with switches for Battery Saver, Enhanced 4G/Relay Mode, and 4-option auto-disconnect selector (`معطّل / 5 د / 10 د / 15 د`).
- **Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - `./gradlew installDebug`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
  - Cold launch: `1451ms`, `SAFE_STANDBY_LAUNCH=True`, `POWER_NET_CARD_VISIBLE=True`, visually verified `iter14_power.png`, explicitly tapped Top Bar `"إنهاء الجلسة"` (`187,386`), `LOGCAT_APP_ERRS=0`.
- **Next Step:** Iteration 15 — Final dead-code cleanup (`mobile_player.html` unused `MediaRecorder` scaffolding), compile & run JVM unit tests, run comprehensive end-to-end 5-tab + Dark/Light theme + memory (`dumpsys meminfo`) + thread + camera-safety emulator verification, write final 15-iteration summary in `PROGRESS.md`, and run final `git commit`.

---

## Iteration 15 — Final Clean Audit, Dead-Code Cleanup & Full E2E Stability Verification
- **Status:** `DONE`
- **Goal:** Remove remaining dead WebView code, expand JVM security/events unit tests, verify zero warnings across app & test compilation, validate all permanent `AGENTS.md` guardrails, and run a complete end-to-end 5-tab + Light/Dark theme + memory/thread/logcat + Camera Hardware Safety verification on `emulator-5556`.
- **Code Changes:**
  - `assets/mobile_player.html`: Removed dead `MediaRecorder` scaffolding (`mediaRecorder`, `recChunks`, `recMime`, `pickSupportedRecMime()`, and dead `mediaRecorder` branches across `__stopManualRecord`, `__prepareForFlush`, `__toggleManualRecord`, `__pauseStream`, `__terminateSessionNow`).
  - `app/src/test/kotlin/com/example/smartdoorcam/SecurityHardeningTest.kt`: Added unit tests covering `DoorSecurityGate.evaluateConfirmationReason()` (App Lock door gate, device lock, safe mode, cellular gate) and `EventsEngine.matchesCategory()` (`face_unknown` / `face_known` separation).
- **Guardrail & Code Quality Audits:**
  - **Protocol Guardrail:** `TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, and `rust-app/src/webrtc_mqtt.rs` confirmed **100% untouched** since baseline commit (`3ef320c`).
  - **UI Standards (`AGENTS.md`):** **0** raw `AlertDialog(`, **0** `CircularProgressIndicator(`, **0** emojis across all Kotlin files; exact `WindowsLightPalette` & `ObsidianDarkPalette` preserved.
  - **Compiler Cleanliness:** `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon`: `BUILD SUCCESSFUL` with **ZERO compiler warnings**.
- **Final End-to-End Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - **Cold Start Time:** `1268ms` (improved **24.6%** vs. `1682ms` baseline).
  - **Strict Camera Hardware Safety:** Verified `LIVE_STANDBY_SAFE=True` (`الكاميرا متوقفة بأمان` + `تشغيل الكاميرا`) across cold launch, all 5 tabs (`الكاميرا`, `الأحداث`, `التسجيلات`, `الأمان`, `الإعدادات`), and Light↔Dark theme switching (`iter15_live_light.png` & `iter15_live_dark.png`). Explicitly tapped Top Bar `"إنهاء الجلسة"` (`187,386`) before stopping.
  - **Memory & Thread Footprint (after full 5-tab traversal):** `TOTAL PSS: 104,639 KB` (~102.2 MB), `TOTAL SWAP: 0 KB`, `Threads: 43`.
  - **Crash / Error Check:** `LOGCAT_APP_ERRS=0` (zero app crashes or runtime exceptions).

---

# 15-Iteration Autonomous Development Loop — Final Executive Summary

| Phase | Iterations | Highlights & Verified Outcomes |
| :--- | :---: | :--- |
| **Audit & Baseline** | 1 | Full codebase audit (`AUDIT_REPORT.md`), clean baseline build & emulator safety verification (`1682ms`). |
| **Performance, Memory & Architecture** | 2–5 | Eliminated Main-Thread Keystore/lock stalls; zero-churn reusable ONNX/YUV buffers + motion-gated YuNet; decoupled H.264 encoder I/O + LRU AES-GCM video cache; bounded bridge thread pool; fixed `MediaPreviewDialog` video-prep leak & Compose recomposition hotspots. Cold start improved from `1682ms` → `1268ms` (`-24.6%`); steady PSS `~102 MB`. |
| **UI/UX Clarity & Camera Safety** | 6–8 | Strict No-Auto-Start Standby protocol + Top Bar Camera Safety Strip (`الكاميرا متوقفة بأمان` + prominent `"إنهاء الجلسة"`); locked `SmartActionDialog` dismiss while `confirmBusy`; concentric segmented tab bars (`20/8/12`); intuitive Arabic security presets replacing raw numeric inputs. |
| **Face AI & Security Hardening** | 9–12 | Multi-angle face embeddings (up to 5/person), top-1/top-2 margin & Laplacian blur gate, 2-frame quality-gated unknown streak + 128-D clustering, EXIF decode; 1-tap unknown→known promotion, Edit/Add-Angle face UI, Alert Snooze; Biometric/PBKDF2-PIN App Lock + `FLAG_SECURE` Privacy Screen; step-up `ReAuthGateDialog`, Keystore DEK overwrite protection, `https://` endpoint check, atomic door-trigger debounce & Android 14+ BAL-safe confirmation notification. |
| **Smart Home Features & Final Polish** | 13–15 | Atomic HD Quick Snapshots (`<= 1280px`) with 10s freshness guard; unified suspicious timeline (`patchEventVideoUrl` eliminating duplicates) + tappable Daily Security Summary Strip; Power-Saving Mode (`8s` static YuNet throttle + `PowerManager` awareness), Unattended Auto-Disconnect (`5/10/15m`), 4G TURN Relay toggle, hardware-safe single-retry mid-stream Smart Reconnect; dead-code removal, zero warnings, 0 logcat errors across full 5-tab Light/Dark E2E test. |

---

# Smooth Scroll, Zero-Jank Transitions & Global RTL Shimmer Loop (8 Cycles)

## Smoothness Cycle 1 — Baseline Profiling (`gfxinfo`) & Root-Cause Audit
- **Status:** `DONE`
- **Baseline Emulator Measurements (`emulator-5556`, Android 15 x86_64 — Tab switches & fast scrolls across Recordings + Events):**
  - `Total frames rendered: 67`, **`Janky frames: 8 (11.94%)`**
  - Frame latency: `p50 = 6ms`, `p90 = 26ms`, **`p95 = 53ms`**, **`p99 = 73ms`**
  - Breakdown: `Number Slow UI thread: 8`, `Number Missed Vsync: 2`, `Slow bitmap uploads: 0`, `Slow issue draw: 0`
  - Memory: `TOTAL PSS: 99,335 KB` (~97.0 MB), `TOTAL SWAP: 0 KB`.
  - Camera Safety Protocol verified: launched in Standby, tapped Top Bar `"إنهاء الجلسة"` (`187,386`) before stopping.
- **Root Causes Pinpointed (100% UI-Thread Contention & Synchronous Hydration):**
  1. **Synchronous Frame-0 Filter/Sort/Group on Main Thread:** Both `RecordingsPage` (`L2676-2703`) and `EventsPage` (`L1427-1455`) compute `countByDay`, `filterAndSort`, and `groupByDay` synchronously in `produceState.initialValue` (and synchronously for lists `<= 60`), blocking Frame 0 for 53–73ms during tab switches and filter toggles.
  2. **Unbounded Parallel Encrypted Photo Decodes & Non-Cancellable Video Semaphore:** `LocalMediaStore.loadPhotoThumbnail()` runs unlimited concurrent AES-256-GCM decrypt + `BitmapFactory` decodes on `Dispatchers.IO`, while `loadVideoThumbnail()` blocks on `java.util.concurrent.Semaphore.acquire()` (ignoring Compose coroutine cancellation when cards fling offscreen!).
  3. **Zero Scroll-Fling Guard & Abrupt Pop in `MediaThumbnail`:** Cards scrolling past during rapid flings immediately trigger disk decryption instead of cancelling on viewport exit; no smooth shimmer→image fade-in transition.
  4. **Missing `contentType` & Un-Memoized Date/Label Formatting in Lazy Lists:** Neither `RecordingsPage` `LazyVerticalGrid` nor `EventsPage` `LazyColumn` declares `contentType`, and `RecordingGridCard`/`EventRowCard` re-run `resolveEpochSec`/`format12HourShort`/`formatArabicRelativeTime` without `remember`.
  5. **Large Batch Window & Missing Bottom Shimmer Loaders:** `RecordingsPage` loads 30 items upfront with a plain text button, `EventsPage` requires manual tap on `"عرض أكثر"`, and `FacesPage` renders all faces at once without incremental pagination or RTL Shimmer skeletons.
  6. **Snapshot State Churn in `Modifier.rtlShimmer`:** `offsetXInWindow` uses `mutableFloatStateOf` written inside `onGloballyPositioned` during horizontal pager swipes instead of a zero-recomposition draw-time ref.
- **Next Step:** Cycle 2 — Upgrade `SkeletonSystem.kt` (`VideoCardSkeleton`, `EventCardSkeleton`, `LoadMoreSkeletonFooter`, zero-recomp `FloatRef` positioning) and overhaul `MediaThumbnail` + `LocalMediaStore` with suspending `kotlinx.coroutines.sync.Semaphore` (2 video / 3 photo), in-flight dedup, viewport-exit cancellation, fling-settle guard, and smooth shimmer→bitmap fade.

---

## Smoothness Cycle 2 — `SkeletonSystem` Upgrades & Bounded Async `MediaThumbnail`
- **Status:** `DONE`
- **Code Changes:**
  - `SkeletonSystem.kt`:
    - Replaced `mutableFloatStateOf` inside `Modifier.rtlShimmer` with a zero-recomposition `ShimmerFloatRef` (eliminates Snapshot state writes during `HorizontalPager` swipes and fast scrolls).
    - Added `LocalScrollBusyProvider` (non-recomposition lambda passing `isScrollInProgress` down to `MediaThumbnail`), `VideoCardSkeleton`, `EventCardSkeleton`, `FacesListSkeleton`, and `LoadMoreSkeletonFooter` (`GRID_MEDIA` / `EVENTS_LIST` / `FACES_LIST`).
  - `LocalMediaStore.kt` & `DoorRepository.kt`:
    - Added suspending, cancellation-cooperative `kotlinx.coroutines.sync.Semaphore` pools (`photoDecodeSemaphore = 3`, `videoDecodeSemaphore = 2`) with `loadPhotoThumbnailAsync()` and `loadVideoThumbnailAsync()`, plus bounded LAN thumbnail fetching.
  - `SubPages.kt` (`MediaThumbnail`):
    - Added viewport-exit `AtomicBoolean` + `DisposableEffect` cancellation guard, non-recomposition fling-settle guard (`LocalScrollBusyProvider` waiting briefly while flinging so skipped cards cancel before touching disk/AES), and smooth `140ms` `graphicsLayer` fade-in over RTL Shimmer (instant `0ms` on RAM cache hit).
- **Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `SAFE_STANDBY=True`, `LOGCAT_APP_ERRS=0`, Slow UI thread frames dropped `8 → 4` (`Janky: 4/35`), explicitly tapped `"إنهاء الجلسة"` (`187,386`) before stopping.
- **Next Step:** Cycle 3 — Overhaul `RecordingsPage` with Frame-0 RTL Shimmer (`SkeletonTransition`), 100% off-thread `Dispatchers.Default` filtering/grouping/counts, incremental 12-item infinite scroll with bottom `LoadMoreSkeletonFooter`, `LocalScrollBusyProvider`, `contentType`, and memoized `RecordingGridCard` date/title formatting.

---

## Smoothness Cycle 3 — `RecordingsPage` Frame-0 RTL Shimmer & Incremental Infinite Scroll
- **Status:** `DONE`
- **Code Changes (`SubPages.kt`):**
  - Introduced `@Immutable private data class RecordingsViewSnapshot` so `RecordingsPage` mounts Frame 0 immediately with `RecordingsGridSkeleton` (`SkeletonTransition` 160ms fade) while computing `countByDay`, `filterAndSort`, aggregate stats, pagination, and `groupByDay` 100% off the Main Thread on `Dispatchers.Default`.
  - Upgraded pagination from 30-item manual button to smooth **12-item incremental infinite scroll** (`visibleLimit` starts at 12, auto-expands `+12` near list end) displaying a bottom RTL `LoadMoreSkeletonFooter(LoadMoreSkeletonMode.GRID_MEDIA)`.
  - Wrapped `LazyVerticalGrid` with `LocalScrollBusyProvider { gridState.isScrollInProgress }`, added explicit `contentType` (`rec_day_header`, `rec_video_card`, `rec_photo_card`, `rec_load_more_shimmer`), and memoized all title/date/relative-time/size formatting in `RecordingGridCard`.
- **Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `REC_VERIFIED=True`, `LOGCAT_APP_ERRS=0`.
  - Visually verified `c3_recordings.png` on `1080x2400` viewport; Janky frames dropped from **`11.94%` → `6.92%`** across 130 rendered scroll frames (`Slow UI thread: 8 → 6`); tapped Top Bar `"إنهاء الجلسة"` (`187,386`) before stopping.
- **Next Step:** Cycle 4 — Apply the same zero-blocking Frame-0 RTL Shimmer + off-thread `Dispatchers.Default` snapshot + automatic incremental 12-item infinite scroll with `LoadMoreSkeletonFooter` + `LocalScrollBusyProvider` + `contentType` to `EventsPage`, plus trim redundant `Surface`/`DropdownMenu` nodes in `EventRowCard` & `RecordingGridCard`.

---

## Smoothness Cycle 4 — `EventsPage` Frame-0 RTL Shimmer, Infinite Scroll & Card Node Reduction
- **Status:** `DONE`
- **Code Changes (`SubPages.kt`):**
  - Introduced `@Immutable private data class EventsViewSnapshot` & `EventsSummarySnapshot` so `EventsPage` mounts Frame 0 immediately with `EventsListSkeleton` (`SkeletonTransition` 160ms fade) while computing `countByDay`, Today Summary stats, category counts, `filterAndSort`, `paginate`, and `groupByDay` 100% off-thread on `Dispatchers.Default`.
  - Upgraded `EventsPage` from manual `"عرض أكثر"` button to automatic **12-item incremental infinite scroll** displaying bottom RTL `LoadMoreSkeletonFooter(LoadMoreSkeletonMode.EVENTS_LIST)`.
  - Wrapped `LazyColumn` with `LocalScrollBusyProvider { listState.isScrollInProgress }` and explicit `contentType` (`ev_day_header`, `ev_media_card`, `ev_text_card`, `ev_load_more_shimmer`).
  - Memoized timestamp/relative-time formatting in `EventRowCard`, replaced static overlay `Surface` wrappers with lightweight `Box` modifiers in `EventRowCard` & `RecordingGridCard`, and gated `DropdownMenu` composition behind `if (menuExpanded)` in `RecordingGridCard`.
- **Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `EVENTS_VERIFIED=True`, `LOGCAT_APP_ERRS=0`.
  - `gfxinfo` across 143 frames (Events + Recordings switches & fast scrolls): `p50 = 7ms`, **`p95 = 34ms`** (down 36% from `53ms` baseline), **`Janky = 6.29%`** (down from `11.94%` baseline); tapped `"إنهاء الجلسة"` (`167,338`) before stopping.
- **Next Step:** Cycle 5 — Extend RTL Shimmer Skeletons, `LocalScrollBusyProvider`, `contentType`, memoized formatting, and incremental pagination with `LoadMoreSkeletonFooter` across `FacesPage`, `SchedulesPage`, `SecurityPage`, and `SettingsPage`.

---

## Smoothness Cycle 5 — Global RTL Shimmer & Incremental Scroll across Faces, Schedules, Security & Settings
- **Status:** `DONE`
- **Code Changes (`SubPages.kt`):**
  - `FacesPage`: Added off-thread `Dispatchers.Default` role filtering with Frame-0 `FacesListSkeleton`, 12-item incremental infinite scroll with bottom RTL `LoadMoreSkeletonFooter(LoadMoreSkeletonMode.FACES_LIST)`, `LocalScrollBusyProvider`, `contentType` on all items, and memoized face creation timestamps.
  - `SchedulesPage`: Added `contentType` on all items, `ScheduleFormSkeleton` fallback during initial load, memoized schedule times/days, and `.rtlButtonShimmer(busy = togglingScheduleId == s.id)` on rows while toggling.
  - `SecurityPage` & `SettingsPage`: Wrapped `SuspiciousRulesSkeleton`, `SettingsFieldsSkeleton` (`SettingsTab.CLOUD`), and `SettingsCardRowsSkeleton` (`SettingsTab.POWER`) with `SkeletonTransition` for smooth 160ms fades.
- **Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `SECURITY_AND_SETTINGS_OK=True`, `LOGCAT_APP_ERRS=0`, tapped `"إنهاء الجلسة"` before stopping.
- **Next Step:** Cycle 6 — Complete audit & 100% coverage of `.rtlButtonShimmer(busy)` on all async buttons/batch selection chips and `confirmBusy` on all async `SmartActionDialog`s (MediaPreview Rename, Events Delete, Recordings Rename & Delete, TLS pin reset), verifying zero raw `AlertDialog`, `CircularProgressIndicator`, or Emojis.

---

## Smoothness Cycle 6 — Global `.rtlButtonShimmer(busy)` & `SmartActionDialog` Compliance Audit
- **Status:** `DONE`
- **Code Changes (`SubPages.kt`):**
  - Wired `confirmBusy` + locked `onDismiss` + RTL button shimmer into all remaining async `SmartActionDialog`s: `MediaPreviewDialog` Rename, `EventsPage` Single/Batch Delete, and `RecordingsPage` Rename & Single/Batch Delete.
  - Added `busy: Boolean` support with `.rtlButtonShimmer(busy)` to `SelectionActionChip` across both `EventsPage` and `RecordingsPage` bottom multi-select action docks (Export, Share, Delete).
  - Added `.rtlButtonShimmer(busy)` to the LAN TLS pin reset async `TextButton` in `SettingsTab.CONNECTION`.
- **Automated Audit & Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `BAD_UI_COUNT=0` (0 `AlertDialog`, 0 `CircularProgressIndicator`), `EMOJI_COUNT=0`, `SAFE_STANDBY=True`, `LOGCAT_APP_ERRS=0`, tapped `"إنهاء الجلسة"` before stopping.
- **Next Step:** Cycle 7 — Stress-test scrolling & repeated tab switching on `emulator-5556` with 60+ encrypted items (triggering multiple incremental `+12` pagination batches & fast flings), profile `dumpsys gfxinfo` & `dumpsys meminfo`, eliminate any remaining UI-thread hotspot, and restore clean emulator state afterward.

---

## Smoothness Cycle 7 — Hotspot Elimination & 77-Item Encrypted Stress Benchmark
- **Status:** `DONE`
- **Hotspot Optimizations Applied:**
  - `SkeletonSystem.kt`: Eliminated per-frame `snapshotFlow { animProgress.value }.collect` coroutine wake-up inside `ShimmerClockHost` by binding `State<Float>` directly on `ShimmerClockController` and reading exclusively inside `DrawScope`.
  - `SubPages.kt` (`MediaThumbnail`): Skipped `animateFloatAsState` & `graphicsLayer` alpha pass completely on instant RAM LRU cache hits (`wasInstantCacheHit == true`), delivering zero-allocation cached scrolling.
  - `SubPages.kt` (`RecordingsPage` & `EventsPage`): Decoupled O(N log N) off-thread filter/sort from O(k) pagination/grouping slice so incremental `+12` scroll batches NEVER re-filter or re-sort the full list.
- **77-Item Encrypted Stress Benchmark (`emulator-5556`, Android 15 x86_64 — 69 encrypted snapshots + 8 encrypted MP4 videos):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, Cold start `1245ms`.
  - **Heavy Multi-Batch Fast Scroll (15 rapid swipes, 384 frames):**
    - **`Janky frames: 5 / 384 (1.30%)`** (down **89%** from `11.94%` Cycle 1 baseline!).
    - **`Number Missed Vsync: 0`**, **`Number Slow bitmap uploads: 0`**.
    - Latency: `p90 = 18ms`, **`p95 = 22ms`** (down **58.5%** from `53ms`), **`p99 = 36ms`** (down **50.7%** from `73ms`).
  - **Rapid Repeated Tab Switching (`Events ↔ Recordings ↔ Security`, 257 frames under 77-item load):**
    - Latency: **`p50 = 6ms`**, **`p90 = 8ms`**, **`p95 = 13ms`** (down **75.5%** from `53ms` baseline!).
  - **Memory & Thread Stability:** `TOTAL PSS: 135,566 KB` (`TOTAL SWAP: 0 KB`), `Threads: 43` (zero thread leak).
  - **Safety & Cleanliness:** `STRESS_STANDBY_SAFE=True`, `STRESS_LOGCAT_ERRS=0`, tapped `"إنهاء الجلسة"`, restored exact emulator media (`19` snapshots, `2` videos).
- **Next Step:** Cycle 8 — Final code hygiene check, full `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon` zero-warning verification, Scope Lock git-diff audit (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `mobile_player.html`, `MainActivity.kt`), final Light/Dark + 5-tab Camera Safety verification, final report in `PROGRESS.md`, and final `git commit`.

---

## Smoothness Cycle 8 — Final Clean Build, Scope-Lock Audit & E2E Verification
- **Status:** `DONE`
- **Strict Scope-Lock & Guardrail Audits:**
  - `git diff 4fd4328..HEAD` across `TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `mobile_player.html`, and `MainActivity.kt`: **`0` diffs (`SCOPE_LOCK_VIOLATIONS=0`)**.
  - Static UI Audit: **`0`** `AlertDialog(`, **`0`** `CircularProgressIndicator(`, **`0`** Emojis; exact `WindowsLightPalette` & `ObsidianDarkPalette` + concentric radii preserved.
  - Clean Build & Test Compile: `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon` → **`BUILD SUCCESSFUL` with `0` compiler warnings**.
- **Final 5-Tab E2E Emulator Verification (`emulator-5556`, Android 15 x86_64):**
  - **Cold Start:** `1272ms`.
  - **Camera Hardware Safety:** `START_SAFE_PILL=True`, `FINAL_SAFE_PILL=True` (`الكاميرا متوقفة بأمان`), explicitly tapped Top Bar `"إنهاء الجلسة"` (`167,338`) before stopping.
  - **5-Tab Traversal + Scroll `gfxinfo` (150 frames):** `p50 = 6ms`, **`p90 = 8ms`** (**-69.2%** vs. `26ms` baseline), **`p95 = 17ms`** (**-67.9%** vs. `53ms` baseline), `Slow bitmap uploads: 0`.
  - **Footprint & Stability:** `TOTAL PSS: 116,296 KB` (~113.6 MB, `TOTAL SWAP: 0 KB`), `Threads: 38`, **`FINAL_LOGCAT_ERRS=0`**.

### Before vs. After Performance Summary (8-Cycle Smoothness Loop)

| Metric (`emulator-5556`, Debug APK) | Cycle 1 Baseline (21 items) | Cycle 7–8 Final (77-item Stress / 5-Tab) | Improvement |
| :--- | :---: | :---: | :---: |
| **Scroll Janky Frames** | `11.94%` | **`1.30%`** (5 / 384 frames, 77 items) | **-89.1% jank** |
| **Missed Vsyncs (Fast Scroll)** | `2` | **`0`** | **Eliminated** |
| **p90 Frame Time (5-Tab / Tab-Switch)** | `26ms` | **`8ms`** | **-69.2%** |
| **p95 Frame Time (5-Tab / 77-Item Scroll)** | `53ms` | **`17ms` / `22ms`** | **-67.9% / -58.5%** |
| **p99 Frame Time (77-Item Scroll)** | `73ms` | **`36ms`** | **-50.7%** |
| **Slow Bitmap Uploads** | `0` | **`0`** | **Zero** |
| **Final Threads / App Errors** | `43` / `0` | **`38` / `0`** | **Lean & Zero Crashes** |

---

# Unrestricted Battery & Background Survival Loop (6 Cycles)

## Battery & Background Cycle 1 — Manifest, Service & Notification Audit
- **Status:** `DONE`
- **Audit Findings:**
  1. **`AndroidManifest.xml`:** Missing `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` and `RECEIVE_BOOT_COMPLETED` permissions, and missing `BootReceiver` (`BOOT_COMPLETED` / `MY_PACKAGE_REPLACED`) to auto-restart `AlertMonitorService` after reboot or app update.
  2. **`MainActivity.kt`:** Zero `PowerManager.isIgnoringBatteryOptimizations()` checks and no first-run `SmartActionDialog` prompting for Unrestricted battery or unified notification status; `onResume()` does not re-poll battery/notification permission state.
  3. **`SubPages.kt` (`SettingsTab.POWER`):** No live Battery Mode (`Unrestricted` vs `Optimized/Restricted`) or Notification Permission status card with 1-tap system intent actions.
  4. **`SmartNotificationCenter.kt`:** `CH_PEOPLE` (`sdc_ch_people_v2`) was created with `IMPORTANCE_DEFAULT` instead of `IMPORTANCE_HIGH`, preventing instant heads-up alerts on face/motion detection.
  5. **`AlertMonitorService.kt`:** No `WorkManager` periodic watchdog verifying background liveness, no centralized Android 12+/15-safe `ensureRunning()` helper, and `MainActivity` skipped launching the service when `direct_cloud` had `alertsEnabled = true` and `cloudPollSeconds = 0`.
- **Scope-Lock Confirmed:** `TuyaWebRtcMqttManager.kt` and `TuyaCloudClient.kt` will remain strictly untouched.
- **Next Step:** Cycle 2 — Add `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` to `AndroidManifest.xml`, build `BatteryOptimizationHelper.kt` (live `StateFlow`, direct system dialog + Samsung/Xiaomi fallbacks, smart session-skip persistence), and wire the first-run `SmartActionDialog` flow + `ON_RESUME` re-check into `MainActivity.kt` (respecting `AppLockOverlay`).

---

## Battery & Background Cycle 2 — `BatteryOptimizationHelper` & First-Run Unrestricted Flow
- **Status:** `DONE`
- **Code Changes:**
  - `AndroidManifest.xml`: Added `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` and `RECEIVE_BOOT_COMPLETED`.
  - Created `BatteryOptimizationHelper.kt`:
    - Live `StateFlow<BackgroundHealthStatus>` tracking `PowerManager.isIgnoringBatteryOptimizations()`, `SmartNotificationCenter.hasNotificationPermission()`, smart session-dismiss & 12h cooldown (`shouldPromptOnLaunch()`), and OEM guidance (`Samsung / Xiaomi / Huawei / OPPO`).
    - `requestUnrestrictedBattery()` invoking direct `Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` (`package:$packageName`) with resilient fallbacks (`ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` → `ACTION_APPLICATION_DETAILS_SETTINGS`).
    - `BatteryUnrestrictedPromptDialog` built on `SmartActionDialog` (Frame-0 RTL, 12.dp spaced buttons, `.rtlButtonShimmer(busy)` on confirm, inline notification activation chip, zero emojis).
  - `MainActivity.kt`: Wired `BatteryOptimizationHelper.refresh()` in `onCreate()`, `onResume()`, and `onRequestPermissionsResult()`, and mounted `BatteryUnrestrictedPromptDialog` after Frame 1 settle (strictly gated behind `!appIsLocked` so it never collides with `AppLockOverlay`).
- **Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `TotalTime: 1425ms`.
  - Verified `PROMPT_VISIBLE=True` on launch (`bat_c2_dialog.png`), dismissed cleanly via `"لاحقاً"`, confirmed `STANDBY_SAFE=True`, tapped Top Bar `"إنهاء الجلسة"` (`167,338`), `LOGCAT_APP_ERRS=0`.
- **Next Step:** Cycle 3 — Add permanent interactive **Battery & Background Survival Card** inside `SettingsTab.POWER` showing live Unrestricted vs Optimized status, Notification permission status, OEM guidance, and `.rtlButtonShimmer(busy)` quick-action buttons.

---

## Battery & Background Cycle 3 — Permanent Battery & Background Status Card in `SettingsTab.POWER`
- **Status:** `DONE`
- **Code Changes:**
  - `BatteryOptimizationHelper.kt`: Added `BatteryBackgroundStatusCard` using `SettingsSectionCard` (exact `WindowsLightPalette` / `ObsidianDarkPalette`, `ON_RESUME` lifecycle auto-refresh, live emerald `"غير مقيّد"` / amber `"مقيّد"` pill badge, notification permission status, OEM battery tip, and `.rtlButtonShimmer(busy)` buttons for direct Unrestricted request + App Battery Settings + Notification Settings).
  - `SubPages.kt`: Mounted `BatteryBackgroundStatusCard` at the top of `SettingsTab.POWER` above camera health so users always have instant 1-tap visibility and control.
- **Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `TotalTime: 1373ms`.
  - Visually verified `bat_c3_power_card.png` (`BATTERY_CARD_OK=True`, `الكاميرا متوقفة بأمان`), tapped Top Bar `"إنهاء الجلسة"`, `LOGCAT_APP_ERRS=0`.
- **Next Step:** Cycle 4 — Harden background survival & instant alerts: add `BootReceiver` (`BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`), add periodic `WorkManager` Watchdog (`MonitorWatchdogWorker`), centralize Android 12+/15-safe `AlertMonitorService.ensureRunning()`, and upgrade `CH_PEOPLE` (`sdc_ch_people_v3`) to `IMPORTANCE_HIGH` for instant heads-up face & motion notifications.

---

## Battery & Background Cycle 4 — `BootReceiver`, `WorkManager` Watchdog & `IMPORTANCE_HIGH` Alerts
- **Status:** `DONE`
- **Code Changes:**
  - `gradle/libs.versions.toml` & `app/build.gradle.kts`: Added `androidx.work:work-runtime-ktx:2.10.1`.
  - Created `BackgroundSurvivalWorker.kt`:
    - `MonitorWatchdogWorker` (15-min `PeriodicWorkRequest` via `WorkManager`) ensuring `AlertMonitorService` & `NightWatchTransitionTracker` survive OEM task killers, Doze wakeups, and Android 15 FGS 6-hour timeouts (never opens camera streams).
    - `BootReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `QUICKBOOT_POWERON`, Direct-Boot-safe via `UserManager.isUserUnlocked`) restoring watchdog & `AlertMonitorService` after device reboot or APK update.
  - `AlertMonitorService.kt`: Added `isActive`, Android 12+/15-safe `ensureRunning()` & `stopIfRunning()`, and watchdog reschedule inside `onTimeout()`.
  - `AndroidManifest.xml`: Registered `BootReceiver`.
  - `SmartNotificationCenter.kt`: Upgraded `CH_PEOPLE` to `sdc_ch_people_v3` with `NotificationManager.IMPORTANCE_HIGH` (deleting legacy `sdc_ch_people_v2` cleanly) and upgraded `motion` priority to `PRIORITY_HIGH` for instant heads-up photo alerts.
  - `MainActivity.kt`: Wired `MonitorWatchdogWorker.schedule` + `AlertMonitorService.ensureRunning` whenever `alertsEnabled` is true, and clean cancellation on disable.
- **Emulator Verification (`emulator-5556`):**
  - `./gradlew installDebug`: `BUILD_OK WARNINGS=0`, `FGS_ACTIVE=True`, `WATCHDOG_JOBS=25`, `CH_PEOPLE_V3_HIGH=True`, `STANDBY_SAFE=True`, `LOGCAT_APP_ERRS=0`, tapped `"إنهاء الجلسة"` before stopping.
- **Next Step:** Cycle 5 — Run true clean first-install E2E test (`adb uninstall` → `./gradlew installDebug`), verify first-run `BatteryUnrestrictedPromptDialog` pops up automatically, grant Unrestricted via system dialog, confirm `dumpsys deviceidle whitelist`, verify live green `"غير مقيّد"` card in `SettingsTab.POWER`, verify background `AlertMonitorService` liveness & instant test notification, confirm zero `logcat *:E` errors, and tap `"إنهاء الجلسة"` before closing.

---

## Battery & Background Cycle 5 — Clean First-Install End-to-End Verification (`emulator-5556`)
- **Status:** `DONE`
- **Clean Install Flow Verified Step-by-Step (`adb uninstall` → `./gradlew installDebug`):**
  1. First launch cold start: `1301ms` (`FRESH_INSTALL_OK=True`); granted Android runtime `RECORD_AUDIO` and `POST_NOTIFICATIONS` prompts cleanly.
  2. **`FIRST_RUN_BATTERY_PROMPT=True`:** `BatteryUnrestrictedPromptDialog` appeared automatically right after runtime permissions (`bat_c5_first_run_prompt.png`).
  3. Tapped `"تفعيل غير مقيّد"` → Android system `"Let app always run in background?"` dialog opened (`bat_c5_system_battery.png`) → tapped Allow.
  4. **`DEVICEIDLE_WHITELISTED=True`:** Verified `adb shell dumpsys deviceidle whitelist` output `user,com.example.smartdoorcam,10067`.
  5. **`SETTINGS_CARD_UNRESTRICTED_GREEN=True`:** Navigated to Settings → `"الطاقة"` and visually verified `bat_c5_unrestricted_card.png` updated live via `ON_RESUME` to emerald `"غير مقيّد — يعمل التطبيق في الخلفية بأمان"` + `"مفعّلة"`.
  6. **Background Survival & Instant Photo Notification:** Fired `"تجربة إشعار مصوّر"` in Settings → `"الاتصال"`, pressed `KEYCODE_HOME`, verified `BG_FGS_SURVIVED=True` (`AlertMonitorService` `isForeground=true`) and `ACTIVE_NOTIFICATIONS_COUNT=6`.
  7. **Camera Hardware Safety & Zero Errors:** Returned to app, confirmed `RETURN_STANDBY_SAFE=True` (`الكاميرا متوقفة بأمان`), explicitly tapped Top Bar `"إنهاء الجلسة"` (`167,338`), verified **`CLEAN_INSTALL_LOGCAT_ERRS=0`**.
- **Next Step:** Cycle 6 — Add JVM unit tests for `BatteryOptimizationHelper.shouldPromptOnLaunch()` & OEM hint detection, run final `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon` with zero warnings, verify Scope-Lock & `AGENTS.md` compliance, finalize `PROGRESS.md`, and run final `git commit`.

---

## Battery & Background Cycle 6 — Final Clean Build, Unit Tests & Audit Summary
- **Status:** `DONE`
- **Code Changes:**
  - `app/src/test/kotlin/com/example/smartdoorcam/SecurityHardeningTest.kt`: Added `batteryOptimizationPromptPolicyRespectsLockWhitelistAndCooldown()` validating fresh-install prompt, AppLock deferral, already-whitelisted suppression, session-skip & 12h cooldown, and OEM hint detection (`Samsung`, `Xiaomi`, `Google`).
- **Final Verification (`emulator-5556`, Android 15 x86_64):**
  - **Protocol Scope-Lock:** `TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `rust-app/src/webrtc_mqtt.rs` → **`0` diffs (`PROTOCOL_SCOPE_VIOLATIONS=0`)**.
  - **`AGENTS.md` Static Audit:** `BAD_UI_COUNT=0` (0 `AlertDialog`, 0 `CircularProgressIndicator`), `EMOJI_COUNT=0`.
  - **Build & Unit Test Compilation:** `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon` → **`BUILD SUCCESSFUL` with `0` warnings**.
  - **Runtime State Confirmed:** `TotalTime: 1369ms`, `FINAL_WHITELISTED=True`, `FINAL_FGS_ACTIVE=True`, `FINAL_CH_HIGH=True` (`sdc_ch_people_v3` `importance=4`), `NO_UNNEEDED_PROMPT_WHEN_WHITELISTED=True`, `FINAL_STANDBY_SAFE=True`, tapped `"إنهاء الجلسة"` (`167,338`), **`FINAL_LOGCAT_ERRS=0`**.

---

# Face Management, Recognition & Cross-Device Transfer Loop (8 Cycles)

## Faces Cycle 1 — Root-Cause Audit of Face Transfer Failure & `FacesPage` Architecture
- **Status:** `DONE`
- **Root Causes Diagnosed in Phone↔Phone & PC Face Transfer (`FaceSyncManager.kt`, `SecurityCrypto.kt`, `SubPages.kt`, `LocalMediaStore.kt`, `rust-app/src/server.rs`):**
  1. **Strict Base64 Decode Fails on Any Whitespace/Newline/Bidi Mark (`SecurityCrypto.kt:L90-104`):** `Base64.getDecoder().decode(b64)` rejects ANY space, `\n`, `\r`, zero-width space, or RTL/LTR mark introduced by WhatsApp/Telegram/SMS/clipboard managers, or surrounding message text, silently returning `null`.
  2. **Uncompressed Oversized Clipboard Payload (`FaceSyncManager.kt:L51-65` & `SubPages.kt:L121,4683`):** `buildSyncPayload()` exports uncompressed JSON including deleted tombstones, 17-digit full `Double` embedding strings, and raw up-to-400KB JPEG thumbnails. With multiple faces / 30 angles, payloads exceed Android Gboard/Samsung Clipboard limits (~64–100 KB) or Binder IPC limit (`TransactionTooLargeException`, uncaught in `copySensitiveToClipboard()`), truncating pasted tokens in `OutlinedTextField(singleLine = true)`.
  3. **Destructive & Incomplete Merge Logic (`FaceSyncManager.kt:L295-349`):**
     - `incoming.updatedAt > existing.updatedAt` silently skips valid faces when the target phone previously deleted a face (newer tombstone) or enrolled the same person earlier/later (clock skew), yet still reports `"تم استيراد ودمج الوجوه بنجاح"`.
     - Replacing `currentMap[incoming.id] = incoming` wipes local `extraEmbeddings` whenever PC LAN sync (which lacked `extra_embeddings`) or a newer phone record arrives.
     - Same-person profiles enrolled separately on two phones (different UUIDs, identical normalized name) create duplicates instead of merging angle embeddings.
  4. **Arabic-Indic PIN Digit Mismatch & Empty Export:** Arabic keyboards often enter Eastern Arabic numerals (`٠-٩`) in PIN fields on one phone while Western digits (`0-9`) are typed on the other; empty active face DBs also allow generating empty bundles.
  5. **UX/Feature Gaps for 8-Cycle Upgrade (`FacesPage`, `FaceAiEngine`, `LocalMediaStore`):**
     - Only single-image picker (`PickVisualMedia`); hard cap of 5 samples (`maxExtra = 4`); no `> 0.96` duplicate angle rejection; no per-sample sharpness `sampleQualities`; no Hybrid (Top-1 Max + Quality-Weighted Centroid) matching; no `computeFaceLearningPercent`.
     - Only 3 hardcoded roles (`عائلة`, `موثوق`, `ضيف`), missing `جار`, `توصيل / خدمات`, and custom roles.
     - Large inline Add Face card consumes ~230dp above the list instead of a side-by-side top row (`إضافة وجه جديد` + `نقل الوجوه`), with no Live Face Learning Status card or per-face `نسبة التعلم: X%` bar.
- **Next Step:** Cycle 2 — Fix all Phone↔Phone & PC face transfer/merge root causes (`SDCF3:` GZIP-compressed compact bundle + `SDCF2:`/`SDCF1:` backward compatibility, whitespace/bidi/Arabic-digit sanitization, smart ID+name multi-angle merge, `.sdcf` file export/import fallback + 1-tap Clipboard Paste, PC `extra_embeddings` preservation) + pure JVM unit tests.

---

## Faces Cycle 2 — Complete Phone↔Phone & PC Face Transfer/Merge Fix + JVM Unit Tests
- **Status:** `DONE`
- **Code Changes:**
  - `SecurityCrypto.kt`:
    - Added `normalizePinDigits()` (Arabic-Indic `٠-٩` & Persian `۰-۹` → ASCII `0-9` with raw fallback on decrypt), `gzipBytes()`/`gunzipBytes()` (25 MB zip-bomb cap), `sanitizeBundleToken()` (strips newlines, spaces, control chars, RTL/LTR bidi marks, and surrounding WhatsApp/Telegram text, fixes URL-safe Base64 & padding), and `encryptPinBundleCompressed()` (`SDCF3:`).
    - Upgraded `decryptPinBundle()` to transparently support `SDCF3:` (compressed), `SDCF2:`, and legacy `SDCF1:` with zero breaking changes to credential bundles (`SDC2:`/`SDC1:`).
  - `LocalMediaStore.kt`:
    - Extended `LocalFaceRecord` with backward-compatible `sampleQualities: List<Float>` (`sample_qualities`), `allEmbeddings()`, and `compactDecimals` JSON rounding.
  - `FaceSyncManager.kt`:
    - Built pure-JVM-testable `FaceTransferEngine` (zero `org.json` stub dependency): compact JSON codec, Arabic-aware `normalizePersonName()`, deduplicated multi-angle union (`mergeEmbeddingsDeduplicated` up to 30 samples, rejecting cosine `> 0.96`), unified `mergeFaces()` (ID + normalized name matching, restoring tombstones on explicit PIN import, non-destructive multi-angle preservation on PC LAN sync), and clear Arabic count/error summaries.
    - Added `compactThumbnailForTransfer()` (`144x144` Q72 ~3–5 KB), `exportEncryptedBundleResult()`, `exportEncryptedBundleToShareFile()` (`.sdcf`), and `importEncryptedBundleFromUri()`.
  - `SubPages.kt`: Hardened `copySensitiveToClipboard()` against `TransactionTooLargeException` (returns `Boolean`) and added `readTextFromClipboard()` for direct clipboard paste bypassing IME truncation.
  - `rust-app/src/state.rs` & `rust-app/src/server.rs`: Added `#[serde(default)]` `extra_embeddings` and `sample_qualities` to `FaceProfile` with `> 0.96` dedup union up to 30 samples in `POST /api/faces/sync` (`cargo check` clean; `webrtc_mqtt.rs` untouched).
  - `SecurityHardeningTest.kt`: Added `faceTransferPinBundleRoundTripWhitespaceArabicPinAndMultiAngleMerge` & `legacySdcf2BundleRemainsBackwardCompatible`.
- **Verification (`emulator-5556` + JVM JUnitCore):**
  - `./gradlew assembleDebug compileDebugUnitTestKotlin installDebug --no-daemon`: `BUILD SUCCESSFUL` with **`0` compiler warnings**.
  - **JVM JUnitCore Execution:** **`OK (43 tests)`** (`SecurityHardeningTest` + `TimelineAndZoomTest` — 100% pass, including Arabic PIN, WhatsApp-mangled `SDCF3:`, wrong-PIN rejection, same-name multi-angle merge, tombstone restore, PC sync angle preservation, and legacy `SDCF2:`).
  - **Rust PC Server Check:** `cargo check` passed cleanly.
  - **Emulator Check:** `TotalTime: 2138ms`, `STANDBY_SAFE=True` (`الكاميرا متوقفة بأمان`), tapped Top Bar `"إنهاء الجلسة"` (`167,338`), `0` app crashes/errors.
- **Next Step:** Cycle 3 — Raise sample capacity to `30` with `> 0.96` duplicate rejection, persist per-sample sharpness `sampleQualities`, implement `computeFaceLearningPercent()` and cached **Hybrid (Top-1 Max + Quality-Weighted Centroid)** recognition in `FaceAiEngine`, and add JVM unit tests.

---

## Faces Cycle 3 — 30-Sample Capacity, `> 0.96` Deduplication, Quality Scores & Hybrid (Max + Centroid) Matching
- **Status:** `DONE`
- **Code Changes:**
  - `ApiClient.kt`: Extended `FaceItem` with `learningPercent: Int` and `avgQuality: Float` (with safe defaults and PC-mode calculation).
  - `LocalMediaStore.kt`:
    - Upgraded `getActiveFaces()` to compute `learningPercent` and `avgQuality` per person via `FaceRecognitionMath.computeRecordLearningPercent()`.
    - Upgraded `appendFaceEmbeddingDetailed()` to store up to **`MAX_FACE_SAMPLES = 30`** samples per person with automatic near-duplicate rejection (`cosine > 0.96f`), quality-aware replacement when at 30-sample capacity, and persistent `sampleQualities`.
  - `FaceAiEngine.kt`:
    - Added pure JVM-testable `FaceRecognitionMath` (`normalizeL2`, `cosineSimilarity`, `qualityWeight`, `computeQualityWeightedCentroid`, `scorePersonHybrid`, `matchBestHybrid`, `computeDiversityScore`, `computeFaceLearningPercent`, `computeRecordLearningPercent`).
    - Precomputed quality-weighted L2-normalized centroids inside `reloadFaceCache()` (`faceModels`) for zero per-frame allocation overhead during live inference.
    - Upgraded `matchEmbeddingDetailed()` to Hybrid scoring (`0.65 * maxSim + 0.35 * centroidSim` with `maxSim >= 0.70` pose-preservation guard and Top-1 vs Top-2 margin).
    - Added `enrollFromBitmapDetailed()` and `addAngleSampleFromBitmapDetailed()` returning structured `SampleEnrollStatus` (`ADDED`, `DUPLICATE_SKIPPED`, `BLURRY_REJECTED`, `NO_FACE`, `FACE_TOO_SMALL`, `CAPACITY_REACHED`) + `totalSampleCount()` and `averageLearningPercent()`.
  - `SecurityHardeningTest.kt`: Added `faceRecognitionMathSupports30SamplesDedupAndHybridCentroidMatching` & `faceLearningPercentScalesAcrossSamplesQualityAndDiversity`.
- **Verification (`emulator-5556` + JVM JUnitCore):**
  - `./gradlew assembleDebug compileDebugUnitTestKotlin installDebug --no-daemon`: `BUILD SUCCESSFUL` with **`0` compiler warnings**.
  - **JVM JUnitCore Execution:** **`OK (45 tests)`** in `2.289s` (100% pass).
  - **Emulator Check:** `TotalTime: 1665ms`, `STANDBY_SAFE=True`, tapped Top Bar `"إنهاء الجلسة"` (`167,338`), **`LOGCAT_APP_ERRS=0`**.
- **Next Step:** Cycle 4 — Implement multi-select batch import (`PickMultipleVisualMedia(30)` + `OpenMultipleDocuments` fallback) in `DoorRepository` & `FacesPage` with sequential `Dispatchers.Default` O(1)-RAM decoding and live determinate progress bar + Arabic accepted/duplicate/rejected stats.

---

## Faces Cycle 4 — Multi-Select Batch Import (Up to 30 Photos) & Live Determinate Progress Bar
- **Status:** `DONE`
- **Code Changes:**
  - `DoorRepository.kt`:
    - Added `FaceBatchImportProgress`, `FaceBatchImportSummary`, and `importFaceBatchFromUris()` supporting both brand-new face creation (first clear photo creates profile, remaining photos up to 30 append angles) and appending up to 30 angles to an existing face.
    - Processes sequentially on `Dispatchers.Default`, decoding 1 bitmap at a time via `decodeBitmapWithExif` and recycling immediately (`O(1)` peak RAM), emitting live per-photo progress (`processed`, `total`, `accepted`, `duplicateSkipped`, `rejected`, `lastLearningPercent`) and triggering one consolidated LAN sync at completion.
  - `SubPages.kt`:
    - Added reusable `FaceBatchProgressCard` (determinate `LinearProgressIndicator` + Arabic status + `مقبولة` / `مكررة` / `مستبعدة` badges + `.rtlButtonShimmer(busy)`).
    - Wired `ActivityResultContracts.PickMultipleVisualMedia(30)` with automatic fallback to `ActivityResultContracts.OpenMultipleDocuments()` (`image/*`) across both Add New Face and Edit Face dialogs (keeping Edit Face open and dismiss-locked while importing).
- **Verification (`emulator-5556`):**
  - `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon`: `BUILD SUCCESSFUL` with **`0` compiler warnings**.
  - Emulator smoke check: `TotalTime: 1376ms`, `STANDBY_SAFE=True`, tapped Top Bar `"إنهاء الجلسة"` (`167,338`), `0` app errors.
- **Next Step:** Cycle 5 — Expand face roles (`عائلة`, `موثوق`, `ضيف`, `جار`, `توصيل / خدمات`, + `"علاقة مخصصة"` custom input) across Add Face, Edit Face, Unknown Visitor Promotion (`EventsPage`), dynamic role filters in `FacesPage`, and role badges/filtering in `EventsPage`.

---

## Faces Cycle 5 — Expanded Built-in Roles & Custom Roles Across `FacesPage` & `EventsPage`
- **Status:** `DONE`
- **Code Changes:**
  - `FaceSyncManager.kt`: Added pure JVM-testable `FaceRoles` (`BUILTIN_ROLES = ["عائلة", "موثوق", "ضيف", "جار", "توصيل / خدمات"]`, `CUSTOM_ROLE_OPTION = "علاقة مخصصة"`, `sanitizeRole()`, `collectFilterRoles()`, `extractRoleFromKnownEvent()`, `collectEventRoleFilters()`).
  - `SubPages.kt`:
    - Added reusable `FaceRoleBadge` (palette-matched badges for all built-in + custom roles) and `FaceRoleSelector` (2-row rounded chip grid + inline custom text field revealed when `"علاقة مخصصة"` is chosen or editing a custom role).
    - Wired `FaceRoleSelector` consistently into Add Face, Edit Face, and `EventsPage` Unknown-Visitor-to-Known promotion dialog.
    - Upgraded `FacesPage` role filter bar to dynamically include all 5 built-in roles plus any user-created custom roles; added role badges on `face_known` cards and a dynamic role sub-filter strip when filtering `"معروفون"` in `EventsPage`.
  - `SecurityHardeningTest.kt`: Added `faceRolesSupportBuiltInCustomSanitizationAndEventExtraction`.
- **Verification (`emulator-5556` + JVM JUnitCore):**
  - `./gradlew assembleDebug compileDebugUnitTestKotlin installDebug --no-daemon`: `BUILD SUCCESSFUL` with **`0` compiler warnings**.
  - **JVM JUnitCore Execution:** **`OK (46 tests)`** in `1.959s` (100% pass).
  - **Emulator Check:** `TotalTime: 1261ms`, `STANDBY_SAFE=True`, tapped Top Bar `"إنهاء الجلسة"` (`167,338`), `0` app errors.
- **Next Step:** Cycle 6 — Redesign `FacesPage` UI: convert `"إضافة وجه جديد"` into a sleek top rectangular button side-by-side in a horizontal `Row` next to `"نقل الوجوه"` (opening clean `SmartActionDialog`s for Add Face & Face Transfer with 1-tap Clipboard Paste + `.sdcf` file share/import), add the **Live Face Learning Status Card**, and add per-face **`نسبة التعلم: X%`** determinate progress bars + contextual angle hints inside every face card.

---

## Faces Cycle 6 — Redesigned `FacesPage` Top Action Row, Live Learning Card & Per-Face `نسبة التعلم: X%`
- **Status:** `DONE`
- **Code Changes:**
  - `SubPages.kt` (`FacesPage`):
    - Replaced the tall inline `"إضافة وجه جديد"` card with a concentric `20/8/12` horizontal `Row` placing **`إضافة وجه جديد`** (primary pill) and **`نقل الوجوه`** (outlined surface2 pill) cleanly side-by-side at the top of `FacesPage`.
    - Added **`حالة التعلم الحي للوجوه`** (Live Face Learning Status Card) showing ONNX AI readiness badge (`المحرك نشط` / `جاهز محلياً` / `متوقف`), quick PC LAN sync trigger with `.rtlButtonShimmer`, 3-column metrics (`الأشخاص`, `العينات المتعلمة`, `قوة القاعدة`), and a clean determinate database strength bar (`drawStopIndicator = {}`).
    - Upgraded every face card with **`نسبة التعلم: X%`**, palette-matched determinate progress bar (`accentEmerald` / `accentBlue` / `warnAmber`), and contextual angle hint (`أضف زوايا أكثر لرفع الدقة` tappable directly to open Edit Face).
    - Built dedicated Frame-0 RTL `SmartActionDialog`s for **Add Face** (name, 5 built-in + custom roles, live camera capture, 30-photo batch import + live progress bar) and **Face Transfer & Sync** (concentric Export/Import tabs, single-line PIN input, Copy PIN token, `.sdcf` encrypted file share, 1-tap Clipboard Paste, `.sdcf` file import, live bundle validator, and PC LAN sync).
- **Emulator Visual Verification (`emulator-5556`):**
  - `./gradlew assembleDebug compileDebugUnitTestKotlin installDebug --no-daemon`: `BUILD SUCCESSFUL` with **`0` compiler warnings**.
  - Verified `LAUNCH=1244ms`, `STANDBY_SAFE=True`, `HAS_ADD_BTN=True`, `HAS_TRANSFER_BTN=True`, `HAS_LIVE_LEARNING_CARD=True`, **`SAME_HORIZONTAL_ROW=True`** (`Y=[886..940]` exact match for both buttons!), `ADD_DLG_HAS_NEIGHBOR/DELIVERY/CUSTOM/BATCH30=True`, visually inspected `c6v2_faces_light.png`, `c6v2_add_dialog.png`, `c6_transfer_dialog.png`, tapped `"إنهاء الجلسة"` (`167,338`), **`LOGCAT_APP_ERRS=0`**.
- **Next Step:** Cycle 7 — Full live emulator E2E verification on `emulator-5556`: import a genuine PIN-encrypted multi-angle `SDCF3:` bundle live inside the app, verify populated Light & Dark mode rendering (Live Learning Card, per-face `نسبة التعلم: X%`, custom role chip), test live round-trip Export → Paste → Deduplicated Merge, clean up test records, confirm Standby Safe + tap `"إنهاء الجلسة"` + `0` logcat errors.

---

## Faces Cycle 7 — Full Live Emulator E2E Verification (`emulator-5556`, Android 15 x86_64)
- **Status:** `DONE`
- **Live End-to-End Flow Verified on `emulator-5556`:**
  1. **Safe Launch:** `TotalTime: 1890ms`, `STANDBY_SAFE=True` (`الكاميرا متوقفة بأمان`).
  2. **Live `.sdcf` PIN Import & Auto-Dedup:** Imported a genuine 5.6 KB GZIP + 600k-PBKDF2 + AES-256-GCM `SDCF3:` bundle (PIN `123456`, 2 people, 17 raw embeddings including 1 duplicate >0.96, built-in role `توصيل / خدمات` & custom role `طبيب العائلة`) directly via `"نقل الوجوه"` → `"استيراد (دمج)"` → `"استيراد ملف (.sdcf)"`.
     - Verified live toast `"تم استيراد 2 وجه جديد بنجاح • الإجمالي 2"` and visually inspected `c7_faces_populated_light.png`: `IMPORTED_AHMED=True`, `IMPORTED_SAMI=True`, `HAS_CUSTOM_ROLE=True` (`طبيب العائلة`), `HAS_DELIVERY_ROLE=True`, `HAS_LEARNING_PCT=True` (`نسبة التعلم: 42%` + clickable `"أضف زوايا أكثر لرفع الدقة"`), Live Learning Card displaying `الأشخاص: 2`, `العينات المتعلمة: 16` (1 near-duplicate auto-filtered!), `قوة القاعدة: 66%` (`قوة جيدة جداً`), and clean `drawStopIndicator = {}` progress bars.
  3. **Live Round-Trip Phone↔Phone PIN Export → Clipboard Paste → Deduplicated Merge:**
     - Exported from inside the running app (PIN `654321` → `"نسخ رمز النقل"` → `SDCF3:` 5458 chars copied), switched to `"استيراد (دمج)"`, tapped `"لصق من الحافظة"` (`c7_transfer_pasted.png`, `PASTE_VALID_BUNDLE=True`), tapped `"استيراد ودمج الوجوه"` → `ROUNDTRIP_CLOSED_DLG=True`, **`ZERO_DUPLICATES_AFTER_MERGE=True` (`ahmed=1, sami=1`)**.
  4. **Edit Dialog Custom Role & 30-Sample Cap:** Visually inspected `c7_edit_dialog.png` — `"علاقة مخصصة"` automatically selected with `"طبيب العائلة"` pre-filled and `"استيراد صور وزوايا (2/30)"` (`EDIT_HAS_30_CAP=True`).
  5. **Clean Cleanup & Camera Safety Exit:** Deleted both synthetic test faces via `SmartActionDialog`, removed temporary `/sdcard/Download/e2e_faces.sdcf`, preserved real saved Tuya credentials, confirmed `FINAL_STANDBY_SAFE=True`, explicitly tapped Top Bar `"إنهاء الجلسة"` (`167,338`), **`LOGCAT_APP_ERRS=0`**.
- **Next Step:** Cycle 8 — Run final clean `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon`, execute full 46-test JVM JUnitCore suite, run Protocol Scope-Lock (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `rust-app/src/webrtc_mqtt.rs`) & `AGENTS.md` static audits (`0` `AlertDialog`, `0` `CircularProgressIndicator`, `0` emojis), run final emulator sanity check, finalize `PROGRESS.md`, and run final `git commit`.

---

## Faces Cycle 8 — Final Clean Build, 46/46 Unit Tests, Static Audits & Delivery
- **Status:** `DONE`
- **Final Verification Matrix:**
  - **Clean Build & Unit Test Compile:** `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin --no-daemon` → **`BUILD SUCCESSFUL`** (`COMPILER_WARNINGS=0`).
  - **JVM JUnitCore Execution:** **`OK (46 tests)`** in `2.421s` (`SecurityHardeningTest` + `TimelineAndZoomTest` — 100% pass).
  - **Rust PC Server Check:** `cargo check` clean (`extra_embeddings` + `sample_qualities` preserved up to 30 samples in `/api/faces/sync`).
  - **Protocol Scope-Lock Audit:** `TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `rust-app/src/webrtc_mqtt.rs` → **`0` diffs (`PROTOCOL_SCOPE_VIOLATIONS=0`)**.
  - **`AGENTS.md` Static UI Compliance:** `RAW_ALERTDIALOG_COUNT=0`, `RAW_SPINNER_COUNT=0`, `EMOJI_COUNT=0`; exact `WindowsLightPalette` & `ObsidianDarkPalette` + `20/8/12` concentric geometry preserved.
  - **Final Emulator Runtime Check (`emulator-5556`):** `FINAL_LAUNCH=1429ms`, `FINAL_STANDBY_SAFE=True`, `TUYA_CREDS_INTACT=True`, explicitly tapped Top Bar `"إنهاء الجلسة"` (`167,338`), **`FINAL_LOGCAT_APP_ERRS=0`**.


---

# Person Profiles, Unlimited Learning Samples & Smart Adaptive Learning (8 Cycles)

## Cycles 1–8 Summary — Complete Person Profiles, Unlimited Encrypted Samples, Visit Analytics, Adaptive Learning & Cross-Tab Linking
- **Status:** `DONE`
- **Cycle 1 — Unlimited Encrypted Sample Store & Visit Analytics Engine:**
  - Created `PersonProfileEngine.kt`: `FaceSampleRecord`, `FaceLearningSuggestion`, `MediaPersonTag`, `PersonVisitStats`, `WeekdayVisitCount`, `PeakTimePeriod`, pure JVM `PersonAnalyticsEngine`, and `SmartAdaptiveLearningPolicy`.
  - Extended `LocalMediaStore.kt`: per-person encrypted sample directory (`local_media/face_samples/<faceId>/samples_index.json` + AES-256-GCM `<sampleId>.jpg`), transparent lazy migration for legacy faces, encrypted `face_suggestions/` store, encrypted `local_media_faces.json` media-to-person index, and automatic person correlation on `listRecordings()`.
  - Removed the hard `30`-sample cap in `FaceAiEngine.kt`, `FaceSyncManager.kt`, `LocalMediaStore.kt`, and `DoorRepository.kt`; bounded pairwise diversity calculation to O(1) (`<= 36` evenly spaced vectors) so 500+ samples compute in `< 0.1ms`.
- **Cycles 2 & 3 — Professional `PersonProfileScreen.kt` (Header, Visit Analytics & Unlimited Training Gallery):**
  - Built full-screen Frame-0 RTL `PersonProfileScreen` with `WindowsLightPalette` & `ObsidianDarkPalette` parity, `PersonProfileSkeleton` RTL shimmer hydration, concentric `20/12` cards, HD gradient-framed avatar, relationship role badge, learning strength bar, Smart Learning Suggestions review banner, Edit Name/Role & Delete Profile `SmartActionDialog`s.
  - Built `PersonVisitAnalyticsCard` displaying Total Visits, Weekly/Daily Visit Rate, Peak Time-of-Day, Last & First Recorded Visits, Top Visited Weekdays, 7-day Saturday→Friday Arabic weekday bar chart, and 4-period (`صباحاً` / `ظهراً` / `مساءً` / `ليلاً`) breakdown.
  - Built progressive paginated 3-column Unlimited Encrypted Training Gallery Grid (`+24` items per scroll step, RTL shimmer placeholders, Arabic clarity badges, individual `SmartActionDialog` sample exclusion with instant centroid + Learning % recalculation, and unlimited multi-photo gallery addition) plus recent related visits timeline.
- **Cycle 4 — Smart Adaptive Learning (`OnDeviceVisionEngine.kt`):**
  - Integrated `SmartAdaptiveLearningPolicy`: high-quality non-duplicate (`<= 0.96`) live detections with per-person 120s visit cooldown automatically enroll when `learningPercent < 85%` (`source = "auto_learn"`) and create an optional `FaceLearningSuggestion` when `learningPercent >= 85%` (never silently mutating mature profiles).
  - Automatically tags saved known-face snapshots and finalized video recordings in `local_media_faces.json` and attaches `faceId`, `personName`, `personRole`, and `suggestionId` to `DoorEventItem`.
- **Cycle 5 — Cross-Tab Profile Linking (`FacesPage`, `EventsPage`, `RecordingsPage`, `MainActivity.kt`):**
  - Added unified clickable `PersonProfileBadgeOverlay` (circular avatar + person name) inside BOTH `EventRowCard` (`EventsPage`) and `RecordingGridCard` (`RecordingsPage`) opening `PersonProfileScreen` directly.
  - Made all `FacesPage` person cards clickable to open `PersonProfileScreen`, removed `/30` cap labels, and added pending suggestion indicator pills.
  - Added inline Smart Learning Suggestion Approve/Dismiss prompt on `EventRowCard` and upgraded unknown visitor events with both **شخص جديد** and **دمج مع شخص** (`SmartActionDialog` picker merging the snapshot into an existing profile).
- **Cycle 6 — `SDCF3:` Unlimited Sync & `AGENTS.md` Static Audit:**
  - `FaceSyncManager` materializes full unlimited samples on `SDCF3:` export / LAN sync and syncs merged samples back into the per-person encrypted sample store on import.
  - Verified `0` raw `AlertDialog`, `0` `CircularProgressIndicator`, `0` emojis, and `0` modifications to `TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, and `mobile_player.html`.
- **Cycle 7 — Live End-to-End Verification on `emulator-5556` (Android 15 x86_64):**
  - Installed freshly built `app-x86_64-debug.apk` preserving the 32 imported faces (`191` samples).
  - Verified Safe Standby on launch (`الكاميرا متوقفة بأمان` — zero auto-streaming).
  - Visually inspected Light & Dark (`ObsidianDarkPalette`) modes on `PersonProfileScreen`, 3-column multi-sample Training Gallery (`بن منير` 6 samples + `حليمة تع ذهبية`), Edit Person & Exclude Sample `SmartActionDialog`s, `EventsPage`, and `RecordingsPage`.
  - Tapped Top Bar **"إنهاء الجلسة"** before exiting; verified `LOGCAT: ZERO_ERRORS`.
- **Cycle 8 — Build, Unit Tests & Git Commit:**
  - Added `PersonProfileAndLearningTest.kt` + updated `SecurityHardeningTest.kt` (verifying 60-sample unlimited storage, O(1) diversity math, `SDCF3:` 60-sample round-trip, `PersonAnalyticsEngine` visit stats/weekdays/peak periods, and `SmartAdaptiveLearningPolicy`).
  - `./gradlew assembleDebug installDebug compileDebugUnitTestKotlin testDebugUnitTest --no-daemon`: **`BUILD SUCCESSFUL`** (`0` errors, `0` compiler warnings, 100% unit tests pass).

---

# On-Demand Headless Native WebRTC Background AI (Zero Idle Sessions)

## Architecture, Implementation & Full Verification
- **Status:** `DONE`
- **Design Goals & User-Approved Policy:**
  - **0 Idle WebRTC Sessions (>98% camera free time):** `AlertMonitorService` polls lightweight Tuya Cloud shadow triggers (`initiative_message`, `doorbell_pic`, `doorbell_active`, `motion_switch`) every `15–20s` via a single API call without holding any P2P camera slot.
  - **Dynamic On-Demand Headless Burst:** On actual motion or doorbell trigger only, opens a silent native Android `libwebrtc` session (`io.getstream:stream-webrtc-android:1.3.10`, zero WebView, zero audio/AudioFocus, screen-off safe) for `3–6s` (early exit on confirmed known face), `5–8s` (normal non-face scan), or up to `20s` (unknown visitor / loitering / tamper), protected by a `25s` hard watchdog and `30s` bounded `PARTIAL_WAKE_LOCK`.
  - **Wi-Fi + 4G/5G Enabled by Default (`backgroundHeadlessAllowCellular = true`):** Works reliably outside the home on cellular networks (~1.5 MB per 6s burst).
  - **People + Vehicles Filter Enabled by Default (`backgroundHeadlessPeopleVehiclesOnly = true`):** Alerts on known/unknown people and coherent vehicles/cars (`VehicleShadowClassifier` + 2-frame confirmation), while automatically muting diffuse shadows/foliage and logging them silently in local events.
  - **Guaranteed Immediate Hardware Release:** Every burst closes explicitly via `TuyaWebRtcMqttManager.stopSession(sid, silent = false)` (`protocol:302`), and opening the foreground Live Camera preempts any active background burst synchronously before starting WebView.
- **Code Changes:**
  - `gradle/libs.versions.toml`, `app/build.gradle.kts`, `AndroidManifest.xml`: Added `io.getstream:stream-webrtc-android:1.3.10` and `WAKE_LOCK` permission.
  - `HeadlessBurstPolicy.kt` (NEW): Pure JVM pre-flight gate, dynamic burst timing window (`3–6s / 5–8s / 20s / 25s`), SDP sanitizer, ICE filter, non-face alert policy, and `VehicleShadowClassifier`.
  - `NativeHeadlessWebRtcClient.kt` (NEW): Screen-off silent native `libwebrtc` receiver matching verified Tuya transceiver order (Audio `SEND_RECV` first, Video `RECV_ONLY` second), `MAXBUNDLE`, 600ms post-DTLS `setResolution(sid, hd=true)`, ~1.5 FPS I420→Bitmap frame sampling with zero queue buildup, and guaranteed `protocol:302` + native C++ disposal.
  - `HeadlessBurstCoordinator.kt` (NEW): Burst arbitrator, foreground preemption (`preemptForForegroundSync`, `setForegroundLiveActive`), bounded `PARTIAL_WAKE_LOCK`, vehicle 2-frame verification, silent shadow logging, doorbell snapshot enrichment, and 60s post-burst `FaceAiEngine.release()` RAM reclaim.
  - `TuyaCloudClient.kt` & `TuyaWebRtcMqttManager.kt` (**Strictly Additive-Only**): Added `pollTriggerShadowSync()` (`+40 / -0` lines) and `isGuardCoolingDown()` (`+13 / -0` lines); `0` existing lines modified; `LocalTuyaBridgeServer.kt` and `mobile_player.html` untouched (`0` diff).
  - `SmartNotificationCenter.kt` & `OnDeviceVisionEngine.kt`: Added in-place doorbell notification upgrade (`DOORBELL_LIVE_NOTIF_ID = 2501`, `silentUpdate`), `"vehicle"` notification spec (`"مركبة أمام الباب"`), `analyzeHeadlessFrame`, and `VehicleShadowClassifier` integration.
  - `AlertMonitorService.kt` & `MainActivity.kt`: Wired `pollTriggerShadowSync`, `HeadlessBurstCoordinator.runBurstSync`, dynamic foreground banner status, clean teardown in `onTaskRemoved`/`onDestroy`/`onTimeout`, and foreground camera preemption.
  - `ApiClient.kt` & `SubPages.kt`: Added persistent headless AI preferences and the **«التعرف الذكي في الخلفية (بدون كمبيوتر)»** Settings section (status strip, master toggle auto-enabling 15s poll, People+Vehicles toggle, Wi-Fi+4G/5G toggle, battery floor `10%/15%/25%`, and `0/15/20/30s` cloud poll selector).
  - `HeadlessBurstPolicyTest.kt` (NEW): Unit test coverage for pre-flight guards, burst timing, vehicle vs shadow classification, SDP stripping, and ICE filtering.
- **Verification Matrix:**
  - **Build & Unit Tests:** `./gradlew assembleDebug compileDebugUnitTestKotlin testDebugUnitTest --no-daemon` → **`BUILD SUCCESSFUL`** (`0` errors, `0` warnings; **`53/53` JVM unit tests pass**: `HeadlessBurstPolicyTest` 4/4, `PersonProfileAndLearningTest` 3/3, `SecurityHardeningTest` 21/21, `TimelineAndZoomTest` 25/25).
  - **Static Audits:** `RAW_ALERTDIALOG_COUNT=0`, `RAW_SPINNER_COUNT=0`, `EMOJI_COUNT=0`; protocol diff confirmed strictly additive (`TuyaCloudClient.kt +40/-0`, `TuyaWebRtcMqttManager.kt +13/-0`, `LocalTuyaBridgeServer.kt 0`, `mobile_player.html 0`).
  - **Live Emulator Verification (`MuMuPlayer x86_64`, Android 15):**
    - Installed `app-x86_64-debug.apk` cleanly; verified Safe Standby (`الكاميرا متوقفة بأمان` — zero auto-streaming).
    - Visually inspected the expanded **«التعرف الذكي في الخلفية (بدون كمبيوتر)»** Settings card in BOTH Light (`WindowsLightPalette`) and Dark (`ObsidianDarkPalette`) modes — crisp RTL, zero clipping/overlap.
    - Verified `logcat` for app process: **`ZERO_ERRORS`**.
    - Returned to Live tab and tapped Top Bar **"إنهاء الجلسة"** (`الكاميرا متوقفة بأمان — لا توجد جلسة نشطة`).

## Real-World Field Test Fixes (Screen-Off Wakeup, DTLS Timing, Standing-Still / Night-IR Face Detection & Diagnostics)
- **Status:** `DONE`
- **Root Causes Diagnosed & Resolved:**
  1. **Screen-Off CPU Suspend Freezing `Thread.sleep`:** Replaced passive `Thread.sleep` in `AlertMonitorService.kt` with an `AlarmManager` `ELAPSED_REALTIME_WAKEUP` wakeup receiver (`BackgroundPollReceiver`, non-exported in `AndroidManifest.xml`), interruptible `Semaphore`, and short 8s bounded `PARTIAL_WAKE_LOCK` strictly around the ~300ms shadow poll.
  2. **Async Config-Save vs. Sleeping Worker Race:** Queued `onToggleAlertsService` on `prefsSaveExecutor` in `MainActivity.kt` so `AppPrefs.save()` finishes strictly before `AlertMonitorService.ensureRunning(wakeImmediate = true)` wakes the polling loop and updates the banner.
  3. **Initial Trigger Swallowing:** Persisted `last_seen_motion_ts` / `last_seen_doorbell_ts` in `SharedPreferences("sdc_monitor_state")` and added `HeadlessBurstPolicy.shouldFireTriggerOnPoll()` so fresh events (`<= 35s` ago) right after enabling are never baseline-swallowed.
  4. **Native WebRTC Handshake Precision (`NativeHeadlessWebRtcClient.kt`):** Moved primary 600ms post-DTLS HD encoder wake strictly to `PeerConnectionState.CONNECTED` (with 2.2s ICE fallback), dynamically extracted remote `a=mid:` from Answer SDP instead of hardcoding `"0"`, removed legacy Plan-B constraints in Unified Plan `createOffer`, used `.duplicate()` safe direct buffers in `i420ToNv21`, and stopped forcing cellular `RELAY`-only unconditionally.
  5. **Standing-Still & Night-IR Recognition (`OnDeviceVisionEngine.kt`):** Bypassed the 3.2s/8.0s static-scene YuNet throttle whenever an on-demand headless burst is active, tuned dark night-IR YuNet threshold (`0.58f` when `meanLum < 70`), and added one-shot cooldown bypass for doorbell/manual test bursts.
  6. **Live Diagnostics & Safe 1-Tap Test (`HeadlessBurstCoordinator.kt`, `SubPages.kt`):** Surfaced last cloud poll timestamp, trigger age, skip reasons, and decoded frame counts in Settings, and added a manual **«تجربة فحص خلفي صامت الآن (6ث)»** button (strictly on user tap, `.rtlButtonShimmer(busy)`).
- **Verification:** `assembleDebug` + `testDebugUnitTest` (`54/54` tests passed, `0` warnings, `0` protocol diffs); visually verified on emulator (`fix_05_events.png` proved live Native Headless WebRTC captured a 94 KB night IR frame at 10:59 PM; disabled emulator polling so PC emulator never competes with user's physical phone; tapped Top Bar **"إنهاء الجلسة"**; `ZERO_ERRORS`).

## Samsung One UI 7 / Android 15 Zero-EGL & 100% Standalone Exact-Alarm Upgrade
- **Status:** `DONE`
- **Permanent Architecture Rule Saved (`AGENTS.md` §5 & `.agents/rules/standalone-no-tuya-app-dependency.md`):**
  - Strictly enforces 100% standalone operation with zero dependency on official Tuya / Smart Life apps (removed `TuyaNotificationBridgeService` completely so the user can permanently uninstall Tuya).
- **Upgrades Preserved & Verified:**
  1. **Zero-EGL CPU ByteBuffer H.264 Decode (`NativeHeadlessWebRtcClient.kt`):** Switched from `EglBase.create()` GPU `SurfaceTexture` to `DefaultVideoDecoderFactory(null)` (`AndroidVideoDecoder.deliverByteFrame()`), eliminating Samsung Exynos/Qualcomm `arm64-v8a` screen-off GPU/EGL stalls, added `remoteSdpMid`→`"0"` ICE fallback, bounds-checked `i420ToNv21`, and exposed `rawSinkFramesCount()` + decode errors in diagnostics.
  2. **100% Standalone Exact Alarm Opt-In (`AndroidManifest.xml`, `SubPages.kt`):** Declared `SCHEDULE_EXACT_ALARM` + live status/1-tap opt-in card inside Background AI Settings so `AlarmManager.setExactAndAllowWhileIdle` wakes Android 12–15 phones on schedule every 15s even when the screen is off and without any external app.
  3. **Night-IR Contrast-Boost & Doorway Edge Coverage (`OnDeviceVisionEngine.kt`):** Expanded default ROI to `0.02..0.98`, accepted full-frame faces during headless bursts, and added a fast `<4ms` low-light contrast-boost YuNet retry when `meanLum < 75` returns 0 raw faces.
  4. **Diagnostic Photo Test Alert (`HeadlessBurstCoordinator.kt`, `SubPages.kt`):** Manual **«تجربة فحص خلفي صامت الآن (6ث)»** always dispatches a photo notification with the actual captured frame + decoded frame count + connection stage, plus a persistent result line in Settings.
- **Verification:** `assembleDebug` + `testDebugUnitTest` (`54/54` passed, `0` warnings, `0` `NotificationListenerService`/`com.tuya.smart` references, `0` `AlertDialog`/`CircularProgressIndicator`/emojis, `0` protocol diffs).

---

# Active Face Attribution Correction & Verified Learning (6 Cycles)

## Correction Cycle 1 — Attribution Pipeline Audit & Architecture Design
- **Status:** `DONE`
- **Audit Summary:**
  - Inspected `PersonProfileEngine.kt`, `FaceAiEngine.kt`, `LocalMediaStore.kt`, `DoorRepository.kt`, `OnDeviceVisionEngine.kt`, `PersonProfileScreen.kt`, and `SubPages.kt` (`EventRowCard` & `RecordingGridCard`).
  - Confirmed events (`DoorEventItem`), recordings (`local_media_faces.json`), unlimited samples (`face_samples/<faceId>/samples_index.json`), learning suggestions (`face_suggestions/`), and live visit analytics (`PersonAnalyticsEngine.computeVisitStats`) are all cleanly decoupled and encrypted locally via AES-256-GCM.
- **Architecture Committed:**
  - Extend `FaceSampleRecord` with backward-compatible `isUserVerified`, `sourceEventId`, `sourceMediaUrl`, and `SOURCE_CORRECTION = "user_correction"`.
  - Add encrypted per-wrong-person `FaceContrastiveNegative` store (`local_face_negatives.json`) and upgrade `FaceRecognitionMath` so user-verified samples get `1.55x` centroid weight + `+0.045` verified-hit bonus while closely matching hard-negative embeddings apply a smooth contrastive margin penalty (`<= 0.18`) against the wrong identity.
  - Build atomic `LocalMediaStore.correctFaceAttribution(...)` + `DoorRepository.correctFaceAttribution(...)` (with encrypted video frame extraction support) to unlearn misattributed auto/suggested samples, enroll/upgrade a verified sample for the correct (or brand-new) person, update events & media tags, and refresh `PersonVisitStats` instantaneously.
  - Surface one unified `CorrectPersonAttributionDialog` (`SmartActionDialog`) from both `EventsPage` (`EventRowCard`) and `RecordingsPage` (`RecordingGridCard` `DropdownMenu`).

## Correction Cycle 2 — Active Correction Learning Engine (`LocalMediaStore`, `FaceAiEngine`, `DoorRepository`, `PersonProfileEngine`)
- **Status:** `DONE`
- **Implemented:**
  - `PersonProfileEngine.kt`: Extended `FaceSampleRecord` (`isUserVerified`, `sourceEventId`, `sourceMediaUrl`, `SOURCE_CORRECTION = "user_correction"`), added `FaceContrastiveNegative`, `FaceAttributionCorrectionResult`, and pure JVM `ActiveCorrectionPolicy` (`shouldUnlearnSampleFromWrongPerson`, `reattributeEventsPure`).
  - `FaceAiEngine.kt`: Upgraded `FaceRecognitionMath` with `1.55x` centroid weighting & `+0.045` verified-hit bonus for user-verified corrections, smooth contrastive hard-negative penalty (`<= 0.18`) against rejected misattributed faces, `extractFaceSampleForCorrection()` with low-light fallback, and `reloadFaceCache()` loading verified flags + contrastive negatives.
  - `LocalMediaStore.kt`: Added encrypted `local_face_negatives.json`, `extractVideoFrameForFaceAi()` (supporting seekable `SDCV1` encrypted videos), sample promotion on verified duplicates, and atomic `correctFaceAttribution()` (unlearn wrong profile + dismiss stale suggestions + record contrastive negative + enroll/create verified target profile + atomically re-attribute events & recording tags).
  - `OnDeviceVisionEngine.kt`, `DoorRepository.kt`, & `PersonProfileScreen.kt`: Linked auto-learned samples & suggestions to originating event/media URLs, exposed off-main-thread `DoorRepository.correctFaceAttribution()`, and added crisp emerald `"مؤكدة"` badge on verified correction samples in the training gallery.

## Correction Cycles 3 & 4 — Unified `CorrectPersonAttributionDialog`, `EventsPage` Action & `RecordingsPage` Menu
- **Status:** `DONE`
- **Cycle 3 (`EventsPage` + Unified `SmartActionDialog`):**
  - Created `CorrectPersonAttributionDialog` in `SubPages.kt` using `SmartActionDialog` (Frame-0 RTL, preview photo/video with current attributed identity pill, concentric 2-mode toggle `شخص مسجل` vs `تسجيل كشخص جديد`, searchable enrolled profiles list with avatars/sample counts/learning %, `FaceRoleSelector`, and `.rtlButtonShimmer(busy)` confirm button).
  - Added **"تصحيح الشخص"** pill action button inside `EventRowCard` alongside `"شخص جديد"` and `"دمج مع شخص"` across both grouped and flat event lists.
- **Cycle 4 (`RecordingsPage` `DropdownMenu`):**
  - Added **"تصحيح الشخص"** `DropdownMenuItem` (with vector `AppIcons.FaceScan` icon) inside `RecordingGridCard`'s `DropdownMenu`, opening the exact same `CorrectPersonAttributionDialog` for both snapshots and encrypted MP4 videos and immediately refreshing the thumbnail `PersonProfileBadgeOverlay` and `PersonProfileScreen`.

## Correction Cycles 5 & 6 — Automated Unit Tests, Live Emulator Verification, Static Audits & Commit
- **Status:** `DONE`
- **Cycle 5 (Unit Tests, Build & Live Emulator Verification):**
  - `SecurityHardeningTest.kt`: Added 3 comprehensive JVM unit tests proving:
    1. `activeCorrectionUnlearnsMisattributedSamplesWhilePreservingBaseGallery` — surgical unlearning of `auto_learn`/`suggestion`/`event` samples by `eventId`, `mediaUrl` (ignoring query params), or cosine `>= 0.90f` while strictly preserving unrelated base gallery & verified samples.
    2. `activeCorrectionVerifiedPriorityAndContrastiveNegativesSeparateConfusedFaces` — verified `1.55x` centroid tilt + `+0.045` hit bonus + contrastive negative penalty (`> 0.10f` drop on `wrongId`) flip a misclassified lookalike angle decisively to `correctId` (`score >= 0.88f`, `margin >= 0.20f`).
    3. `activeCorrectionReattributesEventsRecordingsAndTransfersVisitStatsAtomically` — atomic event & sibling recording re-attribution (`suggestionId` cleared) instantaneously updates `PersonVisitStats.totalVisits` across both profiles (`wrong: 2 -> 1`, `correct: 0 -> 2`).
  - **Build & Unit Tests (`assembleDebug compileDebugUnitTestKotlin testDebugUnitTest`):** `BUILD SUCCESSFUL`, **`0` errors, `0` Kotlin warnings**, **`57 / 57` JVM unit tests passing** (`HeadlessBurstPolicyTest: 5`, `PersonProfileAndLearningTest: 3`, `SecurityHardeningTest: 24`, `TimelineAndZoomTest: 25`).
  - **Live Emulator Verification (`127.0.0.1:16416`, Android `x86_64`):**
    - Verified Safe Standby on launch (`الكاميرا متوقفة بأمان` — zero auto-start).
    - Verified `EventsPage` and `RecordingsPage` rendering cleanly with zero overlap.
    - Opened `RecordingGridCard` `DropdownMenu` → visually verified amber **"تصحيح الشخص"** item → opened `CorrectPersonAttributionDialog` in both **Light (`WindowsLightPalette`)** and **Dark (`ObsidianDarkPalette`)** modes, verified both **`شخص مسجل`** and **`تسجيل كشخص جديد`** concentric tabs, Frame-0 RTL alignment, preview thumbnail pill, face list, role selector, and symmetrical `12.dp`-spaced `SmartActionDialog` buttons.
    - Verified `logcat` **`ZERO_CRASHES`** and explicitly tapped Top Bar **"إنهاء الجلسة"** before concluding (`الكاميرا متوقفة بأمان — لا توجد جلسة نشطة`).
- **Cycle 6 (Static Audits & Final Delivery):**
  - **Protocol Scope-Lock:** `git diff` across `TuyaCloudClient.kt`, `TuyaWebRtcMqttManager.kt`, `LocalTuyaBridgeServer.kt`, and `mobile_player.html` → **`0` diffs**.
  - **`AGENTS.md` Static Audits:** `RAW_ALERT_DIALOG_COUNT=0`, `RAW_SPINNER_COUNT=0`, `ADDED_EMOJI_COUNT=0`, `TUYA_BRIDGE_COUNT=0`.
  - **Fresh Debug APKs Built:** `app-arm64-v8a-debug.apk`, `app-armeabi-v7a-debug.apk`, `app-x86_64-debug.apk`.

---

# Comprehensive Skills-Driven Quality, Performance, ONNX & WebView Audit (6 Cycles)

## Audit Cycle 1 — Baseline Profiler (`android-profiler`) & Path A ANR / Coroutines Audit (`anr-audit-and-fix`, `kotlin-coroutines-flows`)
- **Status:** `DONE`
- **Emulator Baseline (`127.0.0.1:16416`, Android x86_64, Safe Standby `الكاميرا متوقفة بأمان` verified & tapped `"إنهاء الجلسة"`):**
  - **Cold Start:** `1250ms` (`BASELINE_CRASHES=False`)
  - **`gfxinfo` (5-tab traversal + scrolls, 304 frames):** `Janky frames = 8 / 304 (2.63%)`, `p50 = 6ms`, `p90 = 10ms`, `p95 = 17ms`, `p99 = 73ms`, `Missed Vsync = 4`, `Slow UI thread = 8`, `Slow bitmap uploads = 0`, `Slow issue draw = 0`.
  - **`meminfo`:** `TOTAL PSS = 97,368 KB`, `TOTAL SWAP = 0 KB`, `Native Heap PSS = 18,708 KB` (`Alloc = 21,400 KB`), `Dalvik Heap PSS = 17,836 KB`, `Views = 14`, `WebViews = 0`, `Threads = 47`.
- **Path A Static ANR & Coroutines Findings (`ANR risk: yes (MEDIUM)`):**
  1. **`MEDIUM` (`MainActivity.kt:444`):** `onTrimMemory()` (Main Thread) calls `FaceAiEngine.release()`, contending on `FaceAiEngine.lock` + native `OrtSession.close()` while background ONNX threads run.
  2. **`MEDIUM` (`MainActivity.kt:451`):** `onDestroy()` (Main Thread) calls `LocalMediaStore.cleanupOldShareTempFiles(applicationContext, maxAgeMs = 0L)` doing synchronous directory listing & file deletion on Main Thread.
  3. **`MEDIUM` (Swallowed `CancellationException`):** `CameraRebootController.kt:122`, `FaceSyncManager.kt:967`, `DoorRepository.kt:1021/1028/1186`, and `SubPages.kt:771` catch `Throwable`/`Exception` inside coroutines without rethrowing `CancellationException`.
  4. **`LOW` (Non-atomic `StateFlow` read-modify-write):** `_status.value = _status.value.copy(...)` in `FaceSyncManager.kt` & `AppLockManager.kt` should use atomic `.update { ... }`.
  5. **Sync Barrier Leak Audit (Step 4):** `0` off-main attached View mutations (`Toast` calls in receivers/tile services post to Main Looper; `WebView.evaluateJavascript` runs on `Dispatchers.Main`).
- **Dismissed Candidates:** `GlobalScope` (`0`), `runBlocking` (`0`), `SharedPreferences.commit()` (`0`); `AppLockManager` PBKDF2 (`120k` iters) already dispatched on `Dispatchers.Default`; `Thread.sleep` strictly on worker threads.

## Audit Cycle 2 — `edge-to-edge`, `mobile-android-design` & `jetpack-compose-performance` Fixes
- **Status:** `DONE`
- **Fixes Applied:**
  - `AndroidManifest.xml`: Moved `android:windowSoftInputMode="adjustResize"` from `<application>` (where Android ignores it) directly onto `<activity android:name=".MainActivity">`.
  - `MainActivity.kt`:
    - Disabled system nav-bar translucent scrim (`window.isNavigationBarContrastEnforced = false` on SDK 29+) inside `updateSystemBars()`.
    - Replaced `var shellOrigin by remember { mutableStateOf(Offset.Zero) }` + `.onGloballyPositioned` on the root shell with a zero-recomposition `FloatArray(2)` ref updated in `.onPlaced`, and added `.consumeWindowInsets(innerPadding)` right after `.padding(innerPadding)` to guarantee single-source inset consumption with zero double IME padding.
    - Hid bottom-anchored `FloatingNavDock` cleanly when the soft keyboard is visible (`!navOnTop && isImeVisible`) so typing never collides with the dock, and memoized `hasCriticalAlert = remember(events) { ... }`.
    - Added explicit `contentType` (`timeline_video` / `timeline_photo` / `timeline_show_more`) and memoized `remember(...)` date/relative-time/size formatting inside the home `LazyRow` timeline.
  - `AppDialogs.kt`: Added `.imePadding()` to `SmartActionDialog` so every form/search dialog lifts smoothly above the soft keyboard with zero double padding.
  - `SubPages.kt`: Added `.imePadding()` to `EventsPage` (`LazyColumn`) and `RecordingsPage` (`LazyVerticalGrid`) search feeds, and added missing `contentType = "sch_empty"` in `SchedulesPage`.

## Audit Cycle 3 — Concurrency Hardening, ANR Elimination & Clean Domain Verification (`kotlin-coroutines-flows`, `anr-audit-and-fix`, `android-clean-architecture`, `kotlin-testing`)
- **Status:** `DONE`
- **Fixes Applied:**
  - `MainActivity.kt`: Offloaded `FaceAiEngine.release()` in `onTrimMemory()` and `LocalMediaStore.cleanupOldShareTempFiles()` in `onDestroy()` onto `prefsSaveExecutor`, eliminating both `MEDIUM` Main-Thread blocking ANR findings from Cycle 1.
  - `CameraRebootController.kt`, `DoorRepository.kt`, `FaceSyncManager.kt`, `SubPages.kt`: Explicitly rethrew `kotlinx.coroutines.CancellationException` before every catch-all inside coroutine blocks so cancellation propagates cleanly without false error toasts or `vidError = true` flashes.
  - `AppLockManager.kt`, `BatteryOptimizationHelper.kt`, `FaceSyncManager.kt`, `HeadlessBurstCoordinator.kt`, `OnDeviceVisionEngine.kt`: Converted all concurrent read-modify-write `_flow.value = _flow.value.copy(...)` updates to atomic `.update { ... }` / `.updateAndGet(...)`.
  - **Clean Architecture Audit:** Verified `PersonProfileEngine.kt`, `HeadlessBurstPolicy.kt`, `FaceRecognitionMath`, `EventsEngine`, and `DoorSecurityGate` remain 100% pure-Kotlin domain logic with zero Android framework imports, ready for fast JVM TDD execution.

## Audit Cycle 4 — ONNX Numerical Parity & Preprocessing Hardening (`onnx-vision-deploy`)
- **Status:** `DONE`
- **Model Graph & CPU Parity Proof (`onnxruntime 1.26.0` on bundled assets):**
  - `face_detection_yunet_2023mar.onnx`: input `input [1, 3, 640, 640]` float32 BGR `[0..255]` NCHW; outputs `cls/obj/bbox/kps` for strides `8/16/32`.
  - `face_recognition_sface_2021dec.onnx`: input `data [1, 3, 112, 112]` float32 RGB `[0..255]` NCHW; output `fc1 [1, 128]`.
  - **5-Frame Numerical Parity (`ORT_DISABLE_ALL` vs `ORT_ENABLE_BASIC` on `CPUExecutionProvider`, `intraOpThreads=2`):** `yunet_max_abs_diff = 0.00000000`, `sface_min_cosine = 1.00000000` (exceeding `IoU >= 0.90` & `cosine >= 0.99`; zero silent EP fallback).
- **Code Improvements & JVM Parity Tests:**
  - `FaceAiEngine.kt`: Extracted pure-Kotlin `OnnxVisionMath` (`computeLetterbox`, `unletterboxBox`, `unletterboxPoint`, `computeBoxIoU`, `packArgbToBgrNchw`, `packArgbToRgbNchw`, `computeUmeyama2D`) using `roundToInt()` + exact per-axis `invScaleX`/`invScaleY` to eliminate sub-pixel drift on non-divisible aspect ratios (`854x480`, `640x360`, etc.).
  - `FaceAiEngine.kt`: Hardened `extractAssetIfNeeded()` with exact asset byte-length validation and one-shot automatic re-extraction on corrupted `.onnx` load failure, plus explicit `CPUExecutionProvider` startup logging.
  - `SecurityHardeningTest.kt`: Added `onnxVisionMathPreservesLetterboxIoUChannelOrderAndUmeyamaAlignmentParity` verifying `IoU >= 0.99` across 5 aspect ratios, exact YuNet BGR vs SFace RGB NCHW channel order, and `< 0.01 px` 2D Umeyama alignment recovery.

## Audit Cycle 5 — WebView Hardening (`webview-footguns`) & Read-Only WebRTC Diagnostic (`webrtc`)
- **Status:** `DONE`
- **WebView Hardening (`MainActivity.kt`, `AppDialogs.kt`, `SecurityHardeningTest.kt`):**
  - **Off-Main-Thread Startup Gate (`webview-startup-off-the-main-thread`):** Preserved `WebViews = 0` on cold start / Standby and added a guarded `Dispatchers.IO` pre-check (`WebView.getCurrentWebViewPackage()` + `WebSettings.getDefaultUserAgent()`) behind RTL `SkeletonBox(darkStage = true)` when the user taps **"تشغيل الكاميرا"** so broken/missing WebView providers fail cleanly to a manual Retry card instead of crashing or freezing the Main Thread.
  - **Split Construction & Explicit `destroy()` (`webview-in-androidview-lifecycle`):** Added `createSafeWebViewOrFallback()` separating `WebView(ctx)` construction from setup (calling `stopLoading()` + `destroy()` if setup throws) and hardened `AndroidView.onRelease` with parent detachment + `stopLoading()` + `removeJavascriptInterface()` + `loadUrl("about:blank")` + `onPause()` + `destroy()`. Confirmed `0` `CookieManager.flush()` / `getCookie()` calls across the codebase.
  - **Crash-Loop-Safe `onRenderProcessGone` (`webview-renderer-gone-takes-the-app`):** Added pure JVM-testable `WebViewRecoveryPolicy` (unit-tested in `SecurityHardeningTest.kt`): `onRenderProcessGone` always returns `true`, drops/detaches the dead instance (never `reload()`), auto-replaces on OOM kills or first crash, and transitions to manual Retry on repeated crashes within 20s. Also deferred fullscreen layer alpha to `.graphicsLayer { alpha = ... }`.
- **Read-Only `webrtc` Diagnostic (`assets/mobile_player.html` — `0` lines modified, Protocol Scope Lock preserved):**
  - Verified STUN + authenticated TURN `iceServers` (`L661-672`), `onconnectionstatechange` (`L752`), `oniceconnectionstatechange` (`L796`), `ontrack` (`L704`), and `onicecandidate` (`L741`) are wired and explicitly nulled (`L485-488`) on peer teardown.
  - Verified hardware-safe `close_reason === 100` retry stop (`L37, L896-903`) and `getUserMedia` AudioFocus guard (`L1181-1208`).

## Audit Cycle 6 — Independent Code Review (`requesting-code-review`), Fresh Verification (`verification-before-completion`) & Commit
- **Status:** `DONE`
- **Independent Code Review (`b2d2b79..working-tree`) & Resolutions:**
  - **Critical #1 Resolved:** Moved `webViewUnavailableReason` Retry card out of Layer 1 (`zIndex(1f)`) into a mutually exclusive Layer 2 video-slot branch (zero HUD overlap, full touch accessibility, auto-exit fullscreen & reset `playerState`).
  - **Important #1 Resolved:** Assigned `webViewRef = this` strictly last after `loadDataWithBaseURL()` succeeds and cleared it inside `onFailed` (eliminates dangling destroyed `WebView` reference).
  - **Important #2 Resolved:** Wrapped `WindowInsets.ime.getBottom(density) > 0` in `derivedStateOf` so root `Scaffold` never recomposes per IME animation frame.
  - **Important #3 Resolved:** Synchronized session teardown inside `onRenderProcessGone` before incrementing `webViewRecoveryTick` using `recoveringWebViewRef` so `onRelease` never races the replacement WebView's session.
  - **Minor #1–#4 Resolved:** Reset crash-loop counter when `!canStartPlayer`, eliminated duplicate Layer 1 skeleton during warmup, removed dead `HeaderCircleIconBtn`, and strengthened `OnnxVisionMath` letterbox test using independent exact `min(640f/w, 640f/h)` projection.
- **Fresh Verification Evidence (Post-Review):**
  - **Build & JVM Unit Tests (`subst S:`):** `assembleDebug compileDebugUnitTestKotlin testDebugUnitTest` → **`BUILD SUCCESSFUL` (`exit 0`, `0` warnings, `59 / 59` tests passing, `0` failures)**.
  - **Static Guardrails & Scope Lock:** `PROTO_DIFF=0` (`TuyaCloudClient.kt`, `TuyaWebRtcMqttManager.kt`, `LocalTuyaBridgeServer.kt`, `mobile_player.html` untouched), `RAW_ALERT=0`, `RAW_SPIN=0`, `TUYA_BRIDGE=0`, `ADDED_EMOJI=0`.
  - **Emulator Post-Fix Metrics (`127.0.0.1:16416`, Android `x86_64`):**
    - **Cold Start:** `1161ms` (down from `1250ms` baseline, **-7.1%**), `FINAL_SAFE_STANDBY=True`, `FINAL_CRASHES=False`.
    - **`gfxinfo` (5-tab traversal + scrolls, 351 frames):** `p50 = 6ms`, `p90 = 11ms`, `p95 = 17ms`, `Janky = 2.85%`, `Slow bitmap uploads = 0`, `Slow issue draw commands = 0` (settled run `p99 = 44ms` vs `73ms` baseline).
    - **`meminfo`:** `TOTAL PSS = 109,980 KB`, `TOTAL SWAP = 0 KB`, `WebViews = 0`, `Views = 14`, `Threads = 47`.
    - **Camera Hardware Safety:** Confirmed Safe Standby on launch and tapped Top Bar **"إنهاء الجلسة"** (`الكاميرا متوقفة بأمان — لا توجد جلسة نشطة`).

---

# Track 2 — `MaterialExpressiveTheme`, Spatial/Effects `AppMotion` & `InstantMotionScheme` (6 Cycles)

## Motion Cycle 1 — Material 3 `1.5.0` Upgrade & Complete Animation Inventory
- **Status:** `DONE`
- **Upgrade & Build Alignment:**
  - `android-app/gradle/libs.versions.toml`: Pinned `androidxMaterial3 = "1.5.0"` on `androidx-compose-material3` (making `MaterialExpressiveTheme` and `MotionScheme.expressive()` public APIs).
  - `android-app/app/build.gradle.kts` & `android-app/gradle.properties`: Set `compileSdk { version = release(37) { minorApiLevel = 1 } }` (matching locally installed `android-37.1`) with `android.suppressUnsupportedCompileSdk=37.1`, preserving `targetSdk = 36` and `minSdk = 26`.
  - Migrated both Material 3 `1.5.0`-deprecated `Slider(value = ...)` call sites (`MainActivity.kt` `CameraEnhancementPanel` & `SubPages.kt` video scrub bar) to `SliderState(..., trackRange = ...)` for `0` compiler warnings.
  - Inventoried every `tween`, `spring`, `animate*AsState`, `AnimatedVisibility`, and `AnimatedContent` transition across the Android codebase.

## Motion Cycle 2 — `AppMotion`, `InstantMotionScheme`, `SmartDoorCamTheme` & `SkeletonSystem` Integration
- **Status:** `DONE`
- **Architecture Delivered:**
  - Created `AppMotion.kt`:
    - `LocalAnimationsDisabled` root `CompositionLocal` (consumed strictly by non-`MotionScheme` shimmer primitives; zero scattered `if (animationsEnabled)` inside feature screens).
    - `InstantMotionScheme : MotionScheme` returning zero-delay `snap()` across all 6 spatial & effects slots.
    - Pure JVM-testable `MotionPolicy` (`resolveMotionScheme`, `isInstant`, `effectiveReducedMotion`).
    - `AppMotion` helper strictly separating `*Spatial` (`defaultSpatial`/`fastSpatial`/`slowSpatial`) from `*Effects` (`defaultEffects`/`fastEffects`/`slowEffects`), plus logical §4 edge-anchored builders (`edgeFloatingEnter`/`Exit`, `bottomSheetEnter`/`Exit`), fade builders, and `scrollToIndex()` helpers for `LazyListState`/`LazyGridState`.
  - `AppTheme.kt`: Added `SmartDoorCamTheme(darkMode, disableAnimations)` wrapping `MaterialExpressiveTheme` with cached `WindowsLightColorScheme` / `ObsidianDarkColorScheme` singletons (**100% palette preservation, ZERO Dynamic Color, Frame-0 RTL**).
  - `ApiClient.kt`: Added `disableAnimations: Boolean = false` to `ServerConfig` and `KEY_DISABLE_ANIMATIONS` to `AppPrefs` (`loadFastUiOnly`, `load`, `save`).
  - `MainActivity.kt` & `SkeletonSystem.kt`: Switched root `setContent` to `SmartDoorCamTheme` and wired `LocalAnimationsDisabled` + `forceReducedMotion` into `ShimmerClockHost`, `rtlShimmer`, and `rtlButtonShimmer` so `InstantMotionScheme` also halts infinite shimmer loops (`0%` CPU static fallback).

## Motion Cycles 3 & 4 — Strict Spatial (`*Spatial`) & Effects (`*Effects`) Migration
- **Status:** `DONE`
- **Cycle 3 (Spatial Migrations):**
  - Migrated all spatial geometry/position/scale/slide/expand/scroll transitions in `MainActivity.kt` (`pageTopClearance`, `pageBottomClearance`, `dockOffsetY.animateTo`, `dockScale`, `zoomAnim`/`panXAnim`/`panYAnim`, `fsProgress`, `HorizontalPager` `snapAnimationSpec` & `animateScrollToPage`, 5-control drawer `expandVertically`/`shrinkVertically`, `StreamVolumeBoostBar` & `CameraEnhancementPanel` slides, `CameraRebootFloatingBox` `bottomSheetEnter`/`Exit` + `pulseScale`, `SessionExitFloatingBox` `edgeFloatingEnter`/`Exit`, `timelineListState`) and `SubPages.kt` (`MediaPreviewDialog` zoom/pan, `FloatingSelectionDock` `bottomSheetEnter`/`Exit`, Jump-to-Top list/grid scroll) to `AppMotion.*Spatial` & `AppMotion.scrollToIndex()`.
  - Preserved exact `AGENTS.md` §4 logical edge-anchored directions (`+Y -> 0` enter / `0 -> +Y` exit on bottom; mirrored on top).
- **Cycle 4 (Effects Migrations):**
  - Split fullscreen backdrop/HUD alpha into dedicated `fsOverlayAlpha` (`AppMotion.defaultEffects()`) separated from spatial `fsProgress` (`AppMotion.defaultSpatial()`).
  - Migrated `SkeletonTransition` (`SkeletonSystem.kt`), `MediaThumbnail` alpha reveal (`SubPages.kt`), shutter flash, fullscreen HUD fades, volume overlay fade, drag-target guide fade, session-exit backdrop fade, and determinate `CameraRebootFloatingBox` `smoothProgress` bar (`MainActivity.kt`) strictly to critically-damped `AppMotion.*Effects` (ZERO overshoot on alpha, colors, or determinate progress).
  - Verified `0` leftover ad-hoc `spring(` or transition `tween(` calls across the entire Kotlin codebase (only the 3 reduced-motion-gated linear RTL shimmer clock sweeps in `SkeletonSystem.kt`).

## Motion Cycle 5 — «إيقاف الأنيميشن» Settings UI, Physics Unit Tests & Live Emulator Verification
- **Status:** `DONE`
- **Settings UI & Tests:**
  - `SubPages.kt` (`SettingsTab.APPEARANCE`): Added **`الحركة والأنيميشن`** card with **`إيقاف الأنيميشن`** toggle bound to `ServerConfig.disableAnimations` and wired cleanly into `buildCurrentCfg()`.
  - `SecurityHardeningTest.kt`: Added 2 JVM unit tests (`instantMotionSchemeReturnsZeroDelaySnapAndExpressiveSchemeProvidesPhysicalSprings` & `expressiveMotionStrictlySeparatesSpatialBounceFromCriticallyDampedEffects`) proving `SnapSpec(0)` on all 6 `InstantMotionScheme` slots, `dampingRatio < 1.0f` on Expressive spatial springs, and `dampingRatio >= 1.0f` (critically damped, zero overshoot) on Expressive effects specs.
- **Emulator Live Test (`127.0.0.1:16416`, Android `x86_64`):**
  - Visually verified Light (`WindowsLightPalette`) & Dark (`ObsidianDarkPalette`) modes (`t2_standby.png`, `t2_appearance_light.png`, `t2_instant_dark.png`).
  - Verified both **Expressive Mode** (`p50 = 7ms`, `Janky = 4.78%`) and **Disable Animations (`InstantMotionScheme`)** (`100` frames vs `209`, `p50 = 6ms`, `Janky = 2.00%`), Safe Standby (`WebViews = 0`), and tapped Top Bar **"إنهاء الجلسة"** with `0` app errors.

## Motion Cycle 6 — Independent Code Review (`requesting-code-review`), Fixes, Final Verification & Commit
- **Status:** `DONE`
- **Independent Code Review (`29ec012..working-tree`) — All 2 Critical & 6 Important Findings Resolved:**
  1. **Critical #1 (`SubPages.kt` Video Scrub `SliderState`):** Fixed `onValueChangeFinished` to use `(if (userScrubbing) scrubSec else scrubSliderState.value).coerceIn(0f, maxDur)` so tapping on/near the thumb never seeks back to `0:00`, synced `scrubSliderState.value` directly in composition when `!userScrubbing`, and removed `.height(28.dp)` thumb clipping (same clean sync/height fix applied to `MainActivity.kt` `CameraEnhancementPanel` slider).
  2. **Critical #2 (Zoom/Pan Undershoot Below `1.0x`):** Added `updateBounds(lowerBound = 1f)` on `zoomAnim` + `.coerceAtLeast(1f)` at render sites and switched zoom/pan reset & double-tap from `fastSpatial` (`0.6f` damping, `9.48%` overshoot) to `defaultSpatial` (`0.8f` damping) in both `MainActivity.kt` and `SubPages.kt`.
  3. **Important #1 (`AppTheme.kt` Root Recomposition Prevention):** Cached `WindowsLightColorScheme` and `ObsidianDarkColorScheme` as top-level singletons so root state updates never allocate a new `ColorScheme` or invalidate `_localMaterialTheme`.
  4. **Important #2 (`SkeletonSystem.kt` `SizeTransform` Leak):** Appended `.using(null)` to `SkeletonTransition`'s `ContentTransform` so `InstantMotionScheme` never runs Compose's default `StiffnessMediumLow` size spring.
  5. **Important #4 (`MainActivity.kt` Draw-Phase Deferral):** Kept `fsProgressState` / `fsOverlayAlphaState` as `State<Float>` objects with `derivedStateOf` for `inFullscreenSurface`, deferring reads strictly into `drawBehind` and `graphicsLayer`.
  6. **Important #5 (`AppMotion.scrollToIndex`):** Added centralized `LazyListState` / `LazyGridState` helpers obeying `InstantMotionScheme` and wired Jump-to-Top and Live timeline reset without scattered screen checks.
  7. **Important #6 (`MainActivity.kt` Drawer Collapse):** Switched `showControlsDrawer` `shrinkVertically` from `fastSpatial` to `defaultSpatial` to eliminate post-fade height rebound.
- **Fresh Post-Review Verification Evidence:**
  - **Build & Unit Tests (`subst S:`):** `assembleDebug compileDebugUnitTestKotlin testDebugUnitTest` → **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `61 / 61` JVM unit tests passing, `0` failures)**.
  - **Static Guardrails & Scope Lock:** `PROTO_DIFF=0`, `RAW_ALERT=0`, `RAW_SPIN=0`, `TUYA_BRIDGE=0`, `ADDED_EMOJI=0`.
  - **Final Emulator Post-Review Metrics (`127.0.0.1:16416`, Android `x86_64`):**
    - **Cold Start:** `1399ms` (`WebViews = 0`, Safe Standby `الكاميرا متوقفة بأمان`).
    - **`gfxinfo` (208 frames):** `p50 = 6ms`, `p90 = 17ms`, `p95 = 18ms`, `Janky = 3.85%` (improved from `4.78%` pre-review), `GPU p99 = 1ms`.
    - **Camera Hardware Safety & Stability:** Explicitly tapped Top Bar **"إنهاء الجلسة"** (`(167, 338)`), **`APP_FATAL_COUNT=0`**.

---

# Track 3 — Comprehensive Security Audit, WebView Bridge Confinement & GitHub Sanitization (6 Cycles)

## Security Cycle 1 — Intent, Receiver & Component Hardening (`android-intent-security`)
- **Status:** `DONE`
- **Hardening Applied:**
  - Created pure JVM-testable `SecurityPolicies.kt` (`IntentSecurityPolicy`): validates incoming `MainActivity` (`onCreate` / `onNewIntent`) door-confirmation & notification-navigation intents against strict action prefixes, `AppPage` (`LIVE`, `EVENTS`, `RECORDINGS`, `SECURITY_HUB`, `SETTINGS`), `SecurityHubTab` (`FACES`, `SCHEDULES`, `SUSPICIOUS`), and confirmation reason allowlists (`locked`, `cellular`, `safe_mode`, `app_lock`).
  - Rejects `Intent.FLAG_GRANT_*_URI_PERMISSION` flags and Recents history replays (`Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`), and wraps extra parsing in `runCatching` to eliminate `BadParcelableException` DoS on exported `MainActivity`.
  - Removed non-protected OEM `android.intent.action.QUICKBOOT_POWERON` from `BootReceiver` in `AndroidManifest.xml` and `BackgroundSurvivalWorker.kt` (restricting `BootReceiver` exclusively to OS-protected `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`).
  - Confirmed 100% `PendingIntent.FLAG_IMMUTABLE` with explicit component targets across all 8 `PendingIntent` sites, `android:exported="false"` on `DoorActionReceiver`, `BackgroundPollReceiver`, `AlertMonitorService`, and `FileProvider`, `0` `LocalBroadcastManager`, and `0` Tuya/Smart Life companion bridges (§5).

## Security Cycle 2 — Runtime Permissions & Scoped `FileProvider` (`android-permissions-security`)
- **Status:** `DONE`
- **Hardening Applied:**
  - Narrowed `res/xml/file_paths.xml` strictly to `cacheDir` subdirs (`share_tmp/` for transient media shares and `sdcf_export/` for encrypted `.sdcf` bundles — zero `/` or `.`, encrypted `filesDir` never exposed).
  - Isolated `.sdcf` exports into `LocalMediaStore.sdcfExportDir(ctx)` (`FaceSyncManager.kt`) and cleaned both `share_tmp/` and `sdcf_export/` in `cleanupOldShareTempFiles()` and `cleanupTempFiles()`.
  - Attached `ClipData` alongside `Intent.FLAG_GRANT_READ_URI_PERMISSION` on both target `ACTION_SEND`/`ACTION_SEND_MULTIPLE` intents and `Intent.createChooser` (`SubPages.kt`).
  - Migrated `MainActivity.kt` from legacy `ActivityCompat.requestPermissions` + `@Deprecated onRequestPermissionsResult` to `ActivityResultContracts.RequestMultiplePermissions()` and `RequestPermission()` with permanent-denial fallback to app notification settings.
  - Verified `0` broad storage permissions (`READ_EXTERNAL_STORAGE` / `READ_MEDIA_*` — uses zero-permission `PickMultipleVisualMedia`) and `0` `checkCallingOrSelfPermission()` / `enforceCallingOrSelfPermission()` calls.

## Security Cycle 3 — Cryptography, Log Redaction, TLS & Backup Protection (`mobile-security-coder`)
- **Status:** `DONE`
- **Audit & Hardening Applied:**
  - Confirmed `android:allowBackup="false"`, `data_extraction_rules.xml`, and `backup_rules.xml` exclude all domains (`root`, `file`, `sharedpref`, `database`).
  - Confirmed Android Keystore AES-256-GCM DEK wrapping (`SecureCredentialsStore.kt`), PBKDF2-HMAC-SHA256 (`120k` AppLock / `600k` PIN bundles), OS `BiometricPrompt` (zero raw templates), global `cleartextTrafficPermitted="false"` (`network_security_config.xml`), and private-LAN-only TOFU SHA-256 TLS pinning with safe rotation/reset (`LanTlsTrust.kt`).
  - Added `LogRedactionPolicy` (`SecurityPolicies.kt`) with pre-bounded input protection against regex backtracking, redacting `Bearer`/`Basic` auth tokens, query & JSON-quoted secrets (`access_secret`, `access_id`, `api_token`, `token`, `credential`, `password`, `pin`, `sdc_session`, `sign`), `SDC*:`/`SDCF*:` bundles, emails, private LAN IPs, and long hex keys.
  - Applied `LogRedactionPolicy.redact` across `MainActivity.kt` (`onConsoleMessage`, gated behind `BuildConfig.DEBUG`), `AlertMonitorService.kt`, `HeadlessBurstCoordinator.kt`, and `LocalTuyaBridgeServer.kt` (gated loopback port log behind `BuildConfig.DEBUG`).
  - Created hardened `android-app/app/proguard-rules.pro` keeping `@JavascriptInterface`, ONNX Runtime, Stream WebRTC (`org.webrtc.**`, `io.getstream.webrtc.**`), and manifest components while stripping `Log.v`/`Log.d` in minified release builds.

## Security Cycle 4 — WebView Bridge Confinement & Attack-Surface Matrix (`auditing-mobile-webview-bridge-exposure`, `webview-footguns`)
- **Status:** `DONE`
- **Hardening Applied (0 lines modified in `assets/mobile_player.html`):**
  - Added zero-DNS pure-syntax `WebViewBridgeSecurityPolicy` (`SecurityPolicies.kt`) rejecting `userInfo@host` authority tricks, non-loopback `http://`, `data:`, `blob:`, `about:blank`, `file://`, `content://`, `intent://`, and `javascript:` URLs.
  - Enforced exact-origin confinement inside `MainActivity.kt` WebView via `shouldOverrideUrlLoading`, `shouldInterceptRequest` (returns `403 Forbidden` for any non-origin resource/frame), and `onPermissionRequest` (grants `RESOURCE_AUDIO_CAPTURE` strictly to `trustedOrigin`).
  - Hardened WebView settings: `domStorageEnabled = false`, `allowFileAccess = false`, `allowContentAccess = false`, `allowFileAccessFromFileURLs = false`, `allowUniversalAccessFromFileURLs = false`, `setGeolocationEnabled(false)`, `setSupportMultipleWindows(false)`, `javaScriptCanOpenWindowsAutomatically = false`, `mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW`, `safeBrowsingEnabled = true`.
  - Escaped inline `<script>` config JSON via `escapeInlineScriptJson()` (`</`, `<!--`, `\u2028`, `\u2029`) with `.replaceFirst("<script>", ...)` and passed explicit `historyUrl = "$expectedOriginBase/"` to `loadDataWithBaseURL`.
  - Added `X-Frame-Options: DENY` and `Referrer-Policy: no-referrer` headers in `LocalTuyaBridgeServer.kt`.
- **Complete `@JavascriptInterface` Attack-Surface Matrix (`AndroidBridge` in `MainActivity.kt`):**
  | Exposed Method | Purpose | Threat Before Hardening | Hardening Enforced | Residual Risk |
  | :--- | :--- | :--- | :--- | :--- |
  | `onState(jsonStr: String)` | Syncs live player state (stage, resolution, kbps, fps, mute, rec) to Compose HUD | Unbounded JSON memory DoS, unclamped strings/ints, no origin check | `<= 16 KB` limit, strict `mode`/`level` allowlists, sanitized bounded strings, clamped numerics (`connectStage 0..5`), exact `trustedOrigin` check on `bridgeOwnerWebView.url` | **Killed** (confined to trusted origin + schema-bounded) |
  | `onActionResult(kind: String, message: String)` | Displays player toast feedback and refreshes local events/recordings on capture | Arbitrary toast spoofing, control-char injection, arbitrary `kind` trigger, no origin check | Strict 10-item `ALLOWED_ACTION_KINDS` allowlist, control-char/whitespace sanitization (`<= 160` chars), exact `trustedOrigin` check on `bridgeOwnerWebView.url` | **Killed** (confined to trusted origin + allowlisted) |

## Security Cycle 5 — Repository Sanitization & GitHub Publishing Readiness (`https://github.com/khalilkorichi/SmartDoorCam`)
- **Status:** `DONE`
- **Sanitization & Hygiene:**
  - Scrubbed leaked Tuya Device ID and local developer paths from `README.md`, replaced hardcoded developer LAN IP `192.168.100.2` in `ApiClient.kt` defaults with generic `192.168.1.100`, replaced hardcoded `d:\كميرا` in `تشغيل_برنامج_الويندوز.bat` with portable `%~dp0`, and untracked `ai-worker/__pycache__/vision_worker.cpython-312.pyc` (which embedded local paths).
  - Hardened root `.gitignore` and `android-app/.gitignore` covering `.env*`, `local.properties`, `keystore.properties`, `*.jks`/`*.keystore`/`*.pem`/`*.key`, `google-services.json`, `local_tuya_faces_review/`, `faces_db/`, `recordings/`, `snapshots/`, `*.sdcf`, `*.apk`/`*.aab`/`*.exe`, test `*.png` (preserving `android-app/app/src/main/res/**/*.png`), UI `*_ui.xml`/`*_dump.xml`, `__pycache__/`, `*.py[cod]`, `.kotlin/`, `build/`, and `target/`.
  - Created `android-app/local.properties.example` (variable names only) and `SECURITY_GITHUB_CHECKLIST.md` documenting automated audit results (`0` leaked `.env` secrets) and safe GitHub + GitHub Releases publishing workflow.

## Security Cycle 6 — Unit Tests, Independent Code Review (`requesting-code-review`), Fresh Verification & Commit
- **Status:** `DONE`
- **Independent Code Review (`bf89fb5..working-tree`) — All 3 Critical & 5 Important Findings Resolved:**
  1. **Critical #1 (`IntentSecurityPolicy`):** Fixed `"SECURITY"` -> `"SECURITY_HUB"` in `ALLOWED_NAV_PAGES` and added `"SUSPICIOUS"` to `ALLOWED_SECURITY_TABS`; unit test now verifies every `NotificationNavTarget.entries` value resolves to real `AppPage` / `SecurityHubTab` entries.
  2. **Critical #2 (`WebViewBridgeSecurityPolicy`):** Blocked `userInfo@host` authority tricks, removed `data:`/`blob:`/`about:blank` wildcards from `isAllowedSubresourceUrl`/`isAllowedDocumentUrl`/`isAllowedNavigationUrl` so every callback enforces exact `trustedOrigin` match.
  3. **Critical #3 (Python Bytecode Leak):** Untracked `ai-worker/__pycache__/vision_worker.cpython-312.pyc` via `git rm --cached` and added `__pycache__/` + `*.py[cod]` to `.gitignore`.
  4. **Important #1–#5:** Updated `LogRedactionPolicy` for JSON-quoted secrets + `Basic` auth + `credential`/`sdc_session`/`sign` + pre-bounded ReDoS cap; removed Main-Thread DNS calls by switching `WebViewBridgeSecurityPolicy` to pure-syntax `extractTrustedOrigin` computed once at mount; fixed `connectStage` clamp `0..4` -> `0..5`; rejected `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` in `IntentSecurityPolicy`; added `io.getstream.webrtc.**` rules to `proguard-rules.pro`; plus minor hardening (`domStorageEnabled = false`, `escapeInlineScriptJson`, `file_paths.xml` cleanup, `BuildConfig.DEBUG` guard on bridge port log).
- **Fresh Post-Review Verification Evidence:**
  - **Build & JVM Unit Tests (`subst S:`):** `assembleDebug compileDebugUnitTestKotlin testDebugUnitTest` → **`BUILD SUCCESSFUL` (`exit 0`, `0` warnings, `64 / 64` tests passing, `0` failures)**.
  - **Static Guardrails & Secret Scan:** `PROTO_LOCK_DIFF=0` (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `mobile_player.html`, `rust-app/src/webrtc_mqtt.rs` untouched), `RAW_ALERT=0`, `RAW_SPIN=0`, `TUYA_BRIDGE=0`, `CALLING_OR_SELF=0`, `ADDED_EMOJI=0`, `TRACKED_PYC=0`, **`ENV_LEAKS=0`**.
  - **Emulator Post-Review Check (`127.0.0.1:16416`, Android `x86_64`):** Cold start `1177ms`, `WebViews = 0` (Safe Standby), verified live rejection of spoofed `ACTION_VIEW` + `EXTRA_CONFIRM_DOOR_REASON` intent (`0` crashes / `0` spoofed dialog), explicitly tapped Top Bar **"إنهاء الجلسة"** (`(167, 338)`), **`APP_FATAL_COUNT=0`**.

---

# Track 4 — Professional GitHub Releases Auto-Update System (`khalilkorichi/SmartDoorCam`, 6 Cycles)

## Update Cycle 1 — Public `BuildConfig`, Pure SemVer & Release Engine (`AppUpdateEngine.kt`)
- **Status:** `DONE`
- **Implemented:**
  - `android-app/app/build.gradle.kts`: Added validated `GITHUB_UPDATE_REPO` (`"khalilkorichi/SmartDoorCam"`), `GITHUB_REPO_URL`, and `GITHUB_LATEST_RELEASE_API` (`https://api.github.com/repos/khalilkorichi/SmartDoorCam/releases/latest`) — **ZERO GitHub tokens or secrets** — and bumped release metadata to `versionCode = 41`, `versionName = "3.31.0"`.
  - Created pure-Kotlin `AppUpdateEngine.kt` (zero Android imports, 100% JVM-testable): SemVer 2.0 parser/comparator (`v` prefix, 64-bit numeric pre-releases, empty-segment rejection), strict pure-Kotlin JSON parser with `PARSE_ERROR` sentinel, ABI selector (`arm64-v8a` → `armeabi-v7a` → `x86_64` → `x86` → `universal`/generic, preventing `x86-64` false match on `x86`), delimiter-bounded `extractSha256ForAsset()` (`asset.digest` → `checksums.txt` → release body), official GitHub HTTPS host allowlist (port 443 only, zero `userInfo@host`), EMA speed smoothing, and Arabic byte/speed/ETA formatting.

## Update Cycle 2 — Resumable Downloader, SHA-256 Verifier & Scoped Installer (`AppUpdateDownloader.kt`)
- **Status:** `DONE`
- **Implemented:**
  - `AndroidManifest.xml` & `res/xml/file_paths.xml`: Declared `REQUEST_INSTALL_PACKAGES` and scoped `FileProvider` `<cache-path name="updates" path="updates/" />` (strictly isolated under `cacheDir/updates/`).
  - Created `AppUpdateDownloader.kt` (`ResumableUpdateTransfer` + `AppUpdateDownloader`): full `UpdatePhase` state machine (`IDLE`, `CHECKING`, `UP_TO_DATE`, `AVAILABLE`, `DOWNLOADING`, `PAUSED`, `VERIFYING`, `READY_TO_INSTALL`, `ERROR`), HTTP `Range: bytes=<offset>-` Pause/Resume (`206 Partial Content` with `Content-Range` start offset validation + safe `200 OK` truncate fallback), 512 MB download cap, per-hop redirect host validation, off-main-thread cancellable SHA-256 verification, release+asset-scoped `.part`/`.apk` filenames (`scopedBaseName`), serialized `transferMutex` + generation ID + `cancelAndJoin()`, 6-hour silent launch cooldown, live stateless `canRequestPackageInstalls()`, and `ACTION_VIEW` `FileProvider` install intent.

## Update Cycle 3 — 24h Background Check, Dedicated Notifications & Settings Deep-Link
- **Status:** `DONE`
- **Implemented:**
  - `ApiClient.kt`: Added persistent `autoCheckUpdates: Boolean = true` to `ServerConfig` & `AppPrefs`.
  - `SecurityPolicies.kt`: Extended `IntentSecurityPolicy` with `ALLOWED_SETTINGS_TABS = setOf("CONNECTION", "PAIRING", "DOOR", "POWER", "APPEARANCE", "UPDATES")` and 3-part `parseNotificationNavigation(...)`.
  - `SmartNotificationCenter.kt`: Added `CH_UPDATES` channel (`تحديثات التطبيق`), `NotificationNavTarget.SETTINGS_UPDATES`, and per-tag deduplicated `notifyAppUpdateAvailable()` using `PendingIntent.FLAG_IMMUTABLE` targeting `SettingsTab.UPDATES` directly.
  - `BackgroundSurvivalWorker.kt` & `proguard-rules.pro`: Added 24-hour `UpdateCheckWorker` (`NetworkType.CONNECTED`), symmetric `BootReceiver` scheduling/cancellation, and ProGuard keep rule.

## Update Cycle 4 — Professional Updates Tab UI (`SettingsUpdatesTab.kt`, `SubPages.kt`, `MainActivity.kt`)
- **Status:** `DONE`
- **Implemented:**
  - `AppIcons.kt`: Added vector `AppIcons.Download` (zero emojis).
  - Created `SettingsUpdatesTab.kt`: 100% RTL, exact `WindowsLightPalette` / `ObsidianDarkPalette`, `MaterialExpressiveTheme` (`AppMotion.defaultSpatial` for expand/shrink, critically-damped `AppMotion.fastEffects` for determinate progress bar, automatic `InstantMotionScheme` compatibility), `SkeletonTransition` + `.rtlButtonShimmer(busy)`, live download speed/progress/ETA card, full Pause/Resume/Cancel/Install controls, `SmartActionDialog` for Cancel & Install Permission (re-checked live on `ON_RESUME`), and `>= 48.dp` touch targets.
  - `SubPages.kt` & `MainActivity.kt`: Added `SettingsTab.UPDATES` (`التحديثات`) to the concentric `20/8/12` 6-tab Settings bar with emerald dot badge, mirrored badge on `FloatingNavDock`, wired notification deep-link routing, silent startup check with 6h cooldown, and serialized `UpdateCheckWorker` updates off Main Thread.

## Update Cycles 5 & 6 — Real Local HTTP Transfer Tests, Independent Code Review, Fixes & Final Verification
- **Status:** `DONE`
- **Independent Code Review (`e4614bc..working-tree`) — All 4 Critical & 8 Important Findings Resolved:**
  1. **Critical #1 (Cross-version `.part`/`.apk` collision):** Keyed `.part` and `.apk` filenames by release tag + asset SHA-256 prefix (`scopedBaseName`) and purged stale release files.
  2. **Critical #2 (Unverified cached APK trust):** Verified `computeFileSha256Hex(readyFile)` off Main Thread before marking cached APK `verifiedSha256 = true` (deletes & recovers to `AVAILABLE` on mismatch).
  3. **Critical #3 (Start/Pause/Cancel transfer race):** Serialized all transfer commands under `transferMutex`, atomic generation counter `transferGen`, per-transfer pause flag, immediate socket disconnect via `activeConnRef`, `cancelAndJoin()`, `ensureActive()` inside SHA-256 loop, `Content-Range` start validation, and 512 MB cap.
  4. **Critical #4 (`CHECKING` cancellation deadlock):** Dispatched UI checks on process-scoped `AppUpdateDownloader.checkForUpdatesAsync` and restored prior phase on `CancellationException`.
  5. **Important #1–#8:** Guarded `hasAvailableUpdate` with `isNewerVersion` + `ERROR` retry retention; isolated silent checks from UI errors/active downloads; serialized `UpdateCheckWorker.schedule/cancel` strictly after `AppPrefs.save` on `prefsSaveExecutor`; added 6h launch cooldown; skipped redundant Tuya/service refreshes when toggling local UI/update prefs; switched `pendingInstallAfterPermission` to `rememberSaveable` + `rememberUpdatedState(onToast)`; hardened `SimpleJsonParser`, `extractSha256ForAsset` delimiters, `SemVer`, host port allowlist, and `x86-64` ABI matching.
- **Fresh Post-Review Verification Evidence:**
  - **Build & JVM Unit Tests (`subst S:`):** `assembleDebug compileDebugUnitTestKotlin testDebugUnitTest` → **`BUILD SUCCESSFUL` (`exit 0`, `0` Kotlin compiler warnings, `74 / 74` JVM unit tests passing, `0` failures)**: `AppUpdateEngineTest` (10), `HeadlessBurstPolicyTest` (5), `PersonProfileAndLearningTest` (3), `SecurityHardeningTest` (31), `TimelineAndZoomTest` (25).
  - **Static Guardrails & Secret Scan:** `PROTO_LOCK_DIFF=0`, `RAW_ALERT=0`, `RAW_SPIN=0`, `TUYA_BRIDGE=0`, `ADDED_EMOJI=0`, `SECRET_HITS=0`, `ENV_LEAKS=0`.
  - **Emulator Post-Review Verification (`127.0.0.1:16416`, Android `x86_64`):** Cold start `1238ms`, `SAFE_STANDBY_VISIBLE=True`, `UPDATES_DEEPLINK_OK=True` (`v3.31.0`), `WebViews = 0`, `TOTAL PSS = 133,675 KB`, explicitly tapped Top Bar **"إنهاء الجلسة"** (`(167, 338)`), **`APP_FATAL_COUNT=0`**.
  - **Release Artifacts (`v3.31.0`, `versionCode = 41`):** `app-arm64-v8a-debug.apk` (`77.85 MB`), `app-armeabi-v7a-debug.apk` (`67.96 MB`), `app-x86_64-debug.apk` (`81.64 MB`) + generated `checksums.txt`.

---

# Executive Summary — Tracks 1 to 4 (24 Autonomous Cycles Completed)
| Track | Scope | Unit Tests | Compiler Warnings | Protocol Lock Diff | Emulator Stability & Hardware Safety |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **Track 1** (`29ec012`) | Compose/M3, Edge-to-Edge, ANR/Coroutines, ONNX Parity, WebView Footguns | `59 / 59` | `0` | `0` | Cold start `1161ms`, `WebViews = 0`, Safe Standby + **إنهاء الجلسة**, `0` crashes |
| **Track 2** (`bf89fb5`) | `MaterialExpressiveTheme`, Spatial/Effects `AppMotion`, `InstantMotionScheme` | `61 / 61` | `0` | `0` | `p50 = 6ms`, `Janky = 3.85%` (2.0% Instant), `WebViews = 0`, `0` crashes |
| **Track 3** (`e4614bc`) | Intent/Permissions/Crypto/Log Redaction, WebView Origin Confinement, GitHub Sanitization | `64 / 64` | `0` | `0` | Spoofed intent rejected live, `0` `.env` leaks, `WebViews = 0`, `0` crashes |
| **Track 4** (HEAD) | Public GitHub Releases Auto-Updater (SemVer, Resumable HTTP Range, SHA-256, 24h Worker, UI) | `74 / 74` | `0` | `0` | Deep-link to `التحديثات` verified, `v3.31.0` APKs + `checksums.txt` ready, `0` crashes |

---

# Instant Doorbell Incoming Call System & GitHub Release (7 Cycles)

## Doorbell Call Cycle 1 — Architectural Audit, Pure `DoorbellCallEngine.kt` & JVM TDD
- **Status:** `DONE`
- **Implemented:**
  - Audited `AlertMonitorService.kt`, `HeadlessBurstCoordinator.kt`, `HeadlessBurstPolicy.kt`, `OnDeviceVisionEngine.kt`, `SecureCredentialsStore.kt`, and `TuyaCloudClient.kt` (read-only).
  - Created 100% pure-Kotlin, zero-Android-import `DoorbellCallEngine.kt`:
    - Immutable state machine (`Idle`, `Ringing`, `Answered`, `Declined`, `TimedOut`, `Ended`) with strict `callId` guards and non-downgrade of known visitor identity.
    - Configurable ring timeout bounded strictly to `35..45s` (`DEFAULT = 40s`) with elapsed/remaining/expiry helpers and zero-emoji Arabic labels.
    - Cross-source deduplication (`evaluateAndRecordTrigger`) preventing duplicate rings across 1–2s Pulsar push, 15s Cloud Shadow Poll, retries, and rapid bounces while tolerating NTP backward wall-clock steps and keeping local simulator isolated.
    - Depth-bounded (`<= 64`), size-bounded (`<= 256 KB`) pure JSON parser and strict DP trigger allowlist parser (`parsePulsarBusinessPayload`) with fail-closed `targetDeviceId` matching, inactive reset filtering (`false`/`0`/`""`), word-bounded `initiative_message` classification, and SSRF-safe `https://` snapshot URL sanitization.
  - Created `DoorbellCallEngineTest.kt` covering all transitions, timeout bounds, dedup/clock-step/eviction rules, Pulsar DP allowlists, SSRF sanitization, and 500-level deep JSON safety.
- **Cycle 1 Independent Code Review & Post-Review Verification:**
  - Resolved all 2 Critical (unbounded JSON recursion, loose `.contains("doorbell")`/`.contains("motion")` config DP false triggers), 6 Important (fail-closed `devId`, `initiative_message` word boundary + status precedence, `bizData.picUrl` + SSRF sanitizer, backward clock step, `photoVersion` normalization, full test coverage), and 5 Minor findings.
  - Fresh `subst S:` verification: **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `78 / 78` JVM tests passing, `0` protocol diffs)**.

## Doorbell Call Cycle 2 — Isolated Tuya Pulsar WSS (`TuyaPulsarClient.kt`) & `AlertMonitorService.kt` Integration
- **Status:** `DONE`
- **Implemented:**
  - Created isolated `TuyaPulsarClient.kt` (`0` diffs to `TuyaCloudClient.kt` and `TuyaWebRtcMqttManager.kt`):
    - Pure-Kotlin `TuyaPulsarProtocol` with official EU/US/CN/IN host derivation (`mqe.tuya{eu,us,cn,in}.com:8285`), strict path/header injection validation, official MD5 auth password derivation, dual `AES-GCM` & `AES-ECB` decryption with auto-detect, immediate ACK for all messages, strict RFC 6455 codec (coalesced masked client frames, RSV/control-frame checks, mid-frame timeout fatal guard, 512 KB cap), and battery-safe exponential backoff (`5s..5m`, `5m` on HTTP 401/403).
    - Strict TLS (`SNIHostName`, `endpointIdentificationAlgorithm = "HTTPS"`, `HostnameVerifier`), monotonic `sessionId` socket/status isolation, non-blocking async socket teardown (`0` Main-Thread I/O), and monotonic `System.nanoTime()` Ping/Pong keepalive.
  - Wired `TuyaPulsarClient` inside `AlertMonitorService.kt` & `BackgroundPollReceiver` with persistent `ServerConfig` fields (`pulsarInstantEnabled`, `doorbellFullScreenEnabled`, `doorbellRingTimeoutSec` in `ApiClient.kt`), hydrated cross-source dedup (`lastPersistedDoorbellTs` / `lastPersistedMotionTs`), dedicated `doorbellEventExecutor` vs `motionEventExecutor` (preempting lower-priority motion bursts immediately for `<2s` doorbell SLA), bounded 10s screen-off `PARTIAL_WAKE_LOCK` handoff, and automatic 15s Shadow Polling fallback whenever Pulsar is unavailable.
  - Added `TuyaPulsarClientTest.kt` (5 comprehensive JVM tests including golden MD5 auth, AES-GCM/ECB roundtrips, HTTP 403 / bad Accept / RSV / oversized / mid-frame timeout checks, and real loopback RFC 6455 WebSocket handshake + fragmented encrypted doorbell push + ACK + Ping/Pong).
- **Cycle 2 Independent Code Review & Post-Review Verification:**
  - Resolved all 4 Critical (non-blocking async socket close eliminating Main-Thread ANR, monotonic `sessionId` cross-worker socket/status isolation, recreated dual executors eliminating shutdown crashes & 20s doorbell head-of-line blocking, `MainActivity.kt` `shouldRunSvc` + `SubPages.kt` `buildCurrentCfg` preservation), 5 Important (shared hydrated dedup & concurrent motion preservation, automatic 15s shadow fallback when `cloudPollSeconds == 0`, screen-off WakeLock handoff, mid-frame timeout fatal wrap & cancelable connect, `onEvent` exception isolation), and 4 Minor findings.
  - Fresh `subst S:` verification: **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `83 / 83` JVM tests passing, `0` protocol diffs)**.

## Doorbell Call Cycle 3 — Android 10–15+ `CallStyle`, `CH_DOORBELL_CALL` & Live `canUseFullScreenIntent`
- **Status:** `DONE`
- **Implemented:**
  - `AndroidManifest.xml`: Added `USE_FULL_SCREEN_INTENT`, registered non-exported `DoorbellCallActivity` (`showWhenLocked="true"`, `turnScreenOn="true"`, `excludeFromRecents="true"`, `taskAffinity=""`, `launchMode="singleTop"`, `windowSoftInputMode="adjustResize"`), and registered non-exported `DoorbellCallActionReceiver`.
  - `FullScreenCallPermissionHelper.kt` (NEW): Pure `FullScreenCallPolicy` + `DoorbellCallNotificationPolicy` (decoupling `FLAG_INSISTENT`, `onlyAlertOnce`, `silent`, remaining `setTimeoutAfter`, and Android 14–16 `CallStyle` FSI validation with graceful non-`CallStyle` fallback), stateless live `NotificationManager.canUseFullScreenIntent()` check (zero caching, zero `checkSelfPermission`), `ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` launcher with OEM fallbacks, and Frame-0 RTL `FullScreenCallPermissionDialog` (`SmartActionDialog` + `ON_RESUME` re-check + `.rtlButtonShimmer(busy)`).
  - `SmartNotificationCenter.kt`: Added `CH_DOORBELL_CALL` (`IMPORTANCE_HIGH`, `USAGE_NOTIFICATION_RINGTONE`, intermittent vibration, `VISIBILITY_PUBLIC`), `postIncomingDoorbellCallNotification` (`NotificationCompat.CallStyle.forIncomingCall`, downscaled 256px avatar, explicit `PendingIntent.FLAG_IMMUTABLE`, trampoline-free Answer intent -> `MainActivity`), and `cancelIncomingDoorbellCallNotification`.
  - `DoorbellCallActionReceiver.kt`, `DoorbellCallActivity.kt`, & `SecurityPolicies.kt`: Non-exported Decline/Mute/Dismiss receiver with process-death Mute fallback, Frame-0 RTL lockscreen Activity with `onNewIntent` validation, and `IntentSecurityPolicy.validateDoorbellAnswerPayload` / `validateDoorbellShowPayload`.
  - `DoorbellCallInfrastructureTest.kt` (NEW): 3 comprehensive JVM test suites covering Android 10–15+ FSI policy, CallStyle/Mute/Timeout notification plans, and all 4 URI grant flag / replay rejections.
- **Cycle 3 Independent Code Review & Post-Review Verification:**
  - Resolved all 2 Critical (Android 14–16 `CallStyle` FSI validation & automatic fallback; decoupled `FLAG_INSISTENT`/`setOnlyAlertOnce`/`setSilent` fixing Mute audio stop & photo-update ring continuity), 6 Important (`remainingTimeoutMillis`, isolated `taskAffinity=""`, `onNewIntent` validation, process-death Mute cancel fallback, 256px avatar downscaling preventing Binder `TransactionTooLargeException`, removed non-FGS `setColorized`), and 5 Minor findings.
  - Fresh `subst S:` verification: **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `86 / 86` JVM tests passing, `0` protocol diffs)**.

## Doorbell Call Cycle 4 — `DoorbellCallCoordinator.kt`, Full-Screen `DoorbellCallActivity.kt` & Live Visitor Burst Link
- **Status:** `DONE`
- **Implemented:**
  - Created `DoorbellCallCoordinator.kt` (single authoritative dedup & lifecycle owner):
    - Orchestrates real doorbell calls from 1–2s Tuya Pulsar, 15s Shadow Poll, and PC SSE (`startRealDoorbellCall`, preempting any active simulator preview so real visitors are never blocked).
    - Runs 2–4.5s `HeadlessBurstCoordinator` fast doorbell capture (`fastDoorbellCallCapture = true`, deduplicated `onLiveVisitorUpdate`, hard 4.5s dark-frame cap, explicit `protocol:302` teardown, suppressing competing `CH_PEOPLE` notifications via `OnDeviceVisionEngine.setHeadlessBurstContext(..., suppressFaceNotifications = true)`).
    - Provides 100% camera-free local call simulator (`startSimulatedCall`: 0 WebRTC/Tuya/WebView, 1.6s RTL shimmer -> local face/synthetic visitor reveal).
    - Enforces `DoorSecurityGate` + `AppLockManager.requireAuthForDoorOpen` on lockscreen door open with mute-on-handoff & BAL-safe confirmation fallback; mints random UUID `callId` handoff tokens so spoofed external Intents cannot hijack the live camera; clears preview Bitmap references on call end; silences orphaned `FLAG_INSISTENT` notifications after process restart.
  - Built complete flagship `DoorbellCallActivity.kt` (`WindowsLightPalette`/`ObsidianDarkPalette`, `SmartDoorCamTheme` + `MaterialExpressiveTheme` + `InstantMotionScheme` + system Reduced Motion, Frame-0 RTL, `0`-recomposition `drawBehind` concentric pulsing ring waves, isolated 1Hz `DoorbellCallTimerPill`, Frame-0 `SkeletonBox(darkStage = true)` with TalkBack `LiveRegionMode.Polite` -> `AppMotion.*Effects` photo reveal, `>= 56.dp` Answer/Decline/Mute/Door-Open controls with `.rtlButtonShimmer(busy)`).
  - Wired `MainActivity.kt` (`ACTION_ANSWER_DOORBELL_CALL` strictly gated behind `!appIsLocked` + `DoorbellCallCoordinator.consumeAnsweredLiveStart` + `HeadlessBurstCoordinator.remainingPostBurstCooldownMs(750L)`, gating door confirmation dialog on `!appIsLocked`, and one-time `FullScreenCallPermissionDialog`) and `AlertMonitorService.kt`.
- **Cycle 4 Independent Code Review & Post-Review Verification:**
  - Resolved all 2 Critical (lockscreen `requestDismissKeyguard` premature self-finish; `MainActivity` live camera & door-confirm dialog gating behind `AppLockOverlay`), 6 Important (single dedup owner + real press preempting simulator, suppressing competing `CH_PEOPLE` alert, orphaned post-death Mute cancel, burst job cancellation + 750ms `protocol:302` gap + 4.5s dark cap + deduplicated known emits, `previewRef` memory release + PC snapshot fetch, BAL-safe door-open fallback), and 5 Minor findings.
  - Fresh `subst S:` verification: **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `86 / 86` JVM tests passing, `0` protocol diffs)**.

## Doorbell Call Cycle 5 — «مكالمة الجرس الفورية» Settings UI, Camera-Free Simulator & Full Live Emulator Verification
- **Status:** `DONE`
- **Implemented:**
  - Created `SettingsDoorbellCallCard.kt` and integrated it into `SubPages.kt` (`SettingsTab.CONNECTION`) + `MainActivity.kt` (`onlyLocalUiOrUpdatePrefChanged`):
    - Full-screen call over lockscreen toggle (`doorbellFullScreenEnabled`), live stateless Android 14/15+ `canUseFullScreenIntent()` status strip (`ON_RESUME` refresh + 1-tap `48.dp` Settings launcher with `.rtlButtonShimmer(fsiBtnBusy)`), Tuya Pulsar 1–2s instant toggle + live `StateFlow` status badge & free Tuya IoT Message Service guidance, `35 / 40 / 45s` ring auto-timeout selector (`48.dp`), and camera-free local simulator button **«تجربة شاشة رنين الجرس الآن»** (`48.dp`, `.rtlButtonShimmer(simCallBusy)`).
  - Visual screenshot verification caught & fixed an Android `Bitmap.createBitmap(src, 0, 0, w, h) === src` identity-recycling bug in `SmartNotificationCenter.makeCenterSquareIcon`, shortened the 3rd CallStyle pill to `"كتم"`/`"صوت"`, and recycled the distinct `safeAvatar` deterministically in `try/finally`.
- **Live Emulator Verification (`127.0.0.1:16416`, Android `x86_64`, Light `WindowsLightPalette` & Dark `ObsidianDarkPalette`):**
  - Cold start `1224ms`, `SAFE_STANDBY_LAUNCH=True`, `WebViews = 0`.
  - Visually verified `c5_settings_light.png`, `c5_settings_dark.png`, `c5_call_light_v2.png`, and `c5_call_dark_v2.png`: crisp HD visitor photo inside pulsing concentric rings, floating `CallStyle` notification (`sdc_ch_doorbell_call_v1`) with avatar/name/role, working Mute (`كتم الرنين` <-> `إلغاء الكتم`), safe simulator Door-Open gate feedback, Decline close, and Answer returning to Safe Standby (`الكاميرا متوقفة بأمان`).
  - Performance & Safety: `Total frames = 1233`, `Janky = 25 (2.03%)`, `p50 = 17ms`, `p90 = 18ms`, `p95 = 18ms`, `TOTAL PSS = 130,922 KB`, tapped Top Bar **"إنهاء الجلسة"** (`(167, 338)`), **`APP_FATAL_COUNT = 0`**.
- **Cycle 5 Independent Code Review & Post-Review Verification:**
  - `0` Critical findings; fixed cross-file Important finding (`DoorbellCallCoordinator.toggleMute` passing `silentUpdate = updated.muted` so Unmute restarts ringtone audio) and all 5 Minor polish items.
  - Fresh `subst S:` verification: **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `86 / 86` JVM tests passing, `0` protocol diffs)**.

## Doorbell Call Cycle 6 — Comprehensive Pre-Publish Security Audit & Full-Track Review (`f16d648..HEAD`)
- **Status:** `DONE`
- **Automated Static & Secret Audit:**
  - `PROTO_LOCK_DIFF=0` (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `mobile_player.html`, `rust-app/src/webrtc_mqtt.rs` untouched), `RAW_ALERT=0`, `RAW_SPIN=0`, `TUYA_BRIDGE=0`, `CALLING_OR_SELF=0`, `MUTABLE_PI=0`, `ADDED_EMOJI=0`, `BAD_TRACKED_FILES=0`, `SECRET_SCAN_HITS=0` (across 200 tracked files).
- **Cycle 6 Full-Track Independent Code Review & Resolutions:**
  - **Critical #1 Resolved (`DoorActionReceiver.kt` & `DoorbellCallCoordinator.kt`):** Added `appCurrentlyLocked` enforcement inside `DoorSecurityGate.evaluateConfirmationReason` / `confirmationReasonOrNull` and invoked `AppLockManager.onAppForegrounded(appCtx)` inside `DoorbellCallCoordinator.requestDoorOpenFromCall` so an enabled & locked App Lock ALWAYS requires authentication before physical door unlock (even when `requireAuthForDoorOpen == false`), verified by a new JVM unit test in `DoorbellCallInfrastructureTest.kt`.
  - **Important #1–#3 Resolved:** Wired `effectiveFallbackPollSeconds` inside `AlertMonitorService` exception retry alarm (`cloudPollSeconds == 0` screen-off Doze reliability); added `pulsarWakeRefCount` under `pollWakeLockLock` eliminating premature WakeLock release on concurrent Pulsar motion+doorbell bursts; added explicit `DoorbellCallActivity` & `DoorbellCallActionReceiver` keep rules in `proguard-rules.pro`.
  - **Minor #1–#4 Resolved:** Added compact/landscape scroll support in `DoorbellCallActivity.kt`, guarded `activeBurstJobRef` cancellation race, aligned `SmartNotificationCenter.kt` KDoc, and cleaned duplicate Cycle 5 lines in `PROGRESS.md`.
  - Fresh `subst S:` verification: **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `87 / 87` JVM tests passing, `0` protocol diffs)**.

## Doorbell Call Cycle 7 — Release `v3.32.0` (`versionCode = 42`), Checksums, Final Verification & GitHub Publishing Prep
- **Status:** `DONE` *(Local release, artifacts, tag `v3.32.0`, and repository hygiene 100% verified; remote push & `gh release create` gated cleanly on user `gh auth login` / Windows Schannel TLS root)*
- **Version & Build Artifacts:**
  - `android-app/app/build.gradle.kts`: Bumped to **`versionCode = 42`**, **`versionName = "3.32.0"`** (`GITHUB_UPDATE_REPO = "khalilkorichi/SmartDoorCam"`, zero secrets).
  - Built fresh per-ABI APKs & generated `AppUpdateEngine`-compatible SHA-256 `checksums.txt` + Arabic `RELEASE_NOTES_v3.32.0.md` in gitignored `android-app/app/build/outputs/apk/debug/`:
    - `app-arm64-v8a-debug.apk` (`77.99 MB`) — `128239aa00828408ff62ca55ec64ff2ae60d5c85bb5d6946ffe1e9b8c5f948a8`
    - `app-armeabi-v7a-debug.apk` (`68.10 MB`) — `246dd9bf972cfbedb1ef554bcc2e66e3183d308ec5842075b141816b42867875`
    - `app-x86_64-debug.apk` (`81.78 MB`) — `2f616008dbe9f0839b02747aae6f576d0a0f037bd8f00fe0b5ad485fd3f32f95`
- **Final Verification Evidence:**
  - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `87 / 87` JVM tests passing, `0` failures)**.
  - **Final Live Emulator Verification (`127.0.0.1:16416`):** Cold start `1186ms`, `V332_VISIBLE=True` (`v3.32.0 • بناء 42` in `الإعدادات -> التحديثات`), `SAFE_STANDBY_FINAL=True`, `WebViews = 0`, tapped Top Bar **"إنهاء الجلسة"** (`(167, 338)`), **`APP_FATAL_COUNT = 0`**.
  - **GitHub Remote & Auth Pre-Flight Check:** Configured `origin` -> `https://github.com/khalilkorichi/SmartDoorCam.git` and tagged `v3.32.0`; confirmed `https://api.github.com/repos/khalilkorichi/SmartDoorCam/releases/latest` is reachable (HTTP `404`, no published release yet); `gh auth status` requires user sign-in (`gh auth login`) and Git Schannel reported `SEC_E_UNTRUSTED_ROOT`, so remote upload was paused cleanly at the auth/TLS boundary with ready-to-run publish commands.

## Release v3.32.1 (Build 43) — Live WebView Fix, Tuya Pulsar Instant Push & Motion Snapshot Latency Optimization
- **Status:** `DONE`
- **Included Commits since `v3.32.0` (`c58dbb9`):**
  - `f734ce3`: Replaced `WebView.loadDataWithBaseURL` (`data:text/html;base64,...`) with same-origin in-memory virtual player document (`/__sdc_player_<32-hex-nonce>.html`) served by `shouldInterceptRequest` (`200 OK` + strict `CSP`, `no-store`, `nosniff`, `no-referrer`), fixing live camera stream `net::ERR_HTTP_RESPONSE_CODE_FAILURE`, pinning `AndroidBridge` to `playerDocumentUrl`, and preventing calls on destroyed WebViews.
  - `e685b76`: Activated **Tuya IoT Message Service (Pulsar WSS, Central Europe `mqe.tuyaeu.com:8285`)** and polished `SettingsDoorbellCallCard.kt` to show active Arabic confirmation when connected.
  - `0efb3e0`: Added `TuyaAlarmSnapshotClient.kt` (Base64 `v5.0` AES-CBC + `v3.0`/`v4.0` encrypted alarm snapshot decryption, SSRF public-IP + redirect guards, 24h negative capability cache for unsupported endpoints), extended `DoorbellCallEngine.kt` (`devicePropertyMessage` `properties[]`/`propertiesList[]`), added `HeadlessFrameSelector` (`KNOWN_FACE > UNKNOWN_FACE > ACTIVE_MOTION_OR_VEHICLE > FIRST_CLEAR`) preventing late empty frames from overwriting earliest person captures, accelerated initial WebRTC ICE polling (`120ms`), and added warm OAuth pre-warming in `AlertMonitorService.kt`.
- **Version & Build Artifacts:**
  - `android-app/app/build.gradle.kts`: Bumped to **`versionCode = 43`**, **`versionName = "3.32.1"`**; updated `README.md` and generated `RELEASE_NOTES_v3.32.1.md` + `checksums.txt` in gitignored `android-app/app/build/outputs/apk/debug/`:
    - `app-arm64-v8a-debug.apk` (`78.02 MB`, `81814463` bytes) — `9b4f9c3b82779e619dd23106a68eebbb4e40cf14e57320503a2825009669fb17`
    - `app-armeabi-v7a-debug.apk` (`68.13 MB`, `71436719` bytes) — `dc970d43e7e11db05d56b068df7f1145e7a61b08aeddaba878531c341f0907ce`
    - `app-x86_64-debug.apk` (`81.82 MB`, `85789539` bytes) — `1073aa18e2e15234845034e5969277962cd3b10af1a7be2304c43efd5b750fe8`
- **Verification Evidence:**
  - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `90 / 90` JVM tests across 8 suites passing, `0` failures, `PROTO_LOCK_DIFF = 0`)**.
  - **Repository Hygiene Scan (`201` tracked files):** `BAD_TRACKED = 0`, `0` real secrets (`1` synthetic `SecurityHardeningTest.kt` `SDCF3:` redaction test string).
  - **Live Emulator Verification (`127.0.0.1:16416`, `x86_64`):** `INSTALL=Success`, `versionCode=43`, `versionName=3.32.1`, cold start `1425ms`, `SAFE_STANDBY_LAUNCH=True`, `WebViews: 0`, `UPDATES_TAB_V3321=True`, `BUILD43=True`, tapped Top Bar **"إنهاء الجلسة"** (`167,338`), `END_WV=0`, `FATAL_COUNT=0`, `APP_ERR_401=0`.

## Unified Contextual Top Header & Compact Events/Recordings Filter Redesign (6 Cycles — `c501929..HEAD`)
- **Status:** `DONE`
- **Summary of Architectural Changes (Cycles 1–4):**
  - **Cycle 1 (Baseline Audit on `1080×2400 @ 420dpi` Emulator):** Measured pinned chrome consuming `1317 px` (`502 dp`, 54.9% of screen) above first day header in `EventsPage`, `1112 px` (`424 dp`, 46.3%) in `RecordingsPage`, and `689 px` (`262 dp`) above segmented tabs in `SecurityHubPage` (`gfxinfo`: `Janky 7.63%`, `p50 7ms`, `p90 21ms`, `p95 44ms`, `p99 400ms`; `TOTAL PSS 240,938 KB`; `WebViews: 0`).
  - **Cycle 2 (Contextual `TopAppHeaderCard` & Zero Duplicate Headers):**
    - Created pure-Kotlin `HeaderAndFilterState.kt` (`HeaderContextPolicy` + `LibraryFilterPolicy` + `ActiveSecondaryFilterChip`).
    - Upgraded `TopAppHeaderCard` (`MainActivity.kt`) with `@Immutable TopHeaderContext` synced to `pagerState.currentPage`: renders the full fixed **«كاميرا الباب الذكية»** camera/network/storage card strictly on `AppPage.LIVE`, and transitions via `AnimatedContent` (`AppMotion.fastSpatial` + `AppMotion.fastEffects`, automatic `InstantMotionScheme` compatibility) to each active tab's icon, title, and live Arabic stats (`الأحداث والتنبيهات`, `مكتبة التسجيلات`, `مركز الأمان`, `الإعدادات`), while keeping the Camera Safety Bar (`الكاميرا متوقفة بأمان` / `جلسة الكاميرا نشطة` + `إنهاء الجلسة`), Dark Mode toggle, and unified Refresh button (including LAN face sync on `SECURITY_HUB + FACES` with `.rtlButtonShimmer(busy)` + `headerRefreshRunning` concurrency guard) permanently accessible across all 5 tabs.
    - Removed all 4 duplicate `PageHeader` blocks and duplicate per-page Refresh buttons from `EventsPage`, `RecordingsPage`, `SecurityHubPage`, and `SettingsPage`.
  - **Cycle 3 & Cycle 4 (Unified Compact Toolbar, Single Quick Filter Row, Concentric `20/8/12` Expandable Tray & 1:1 Skeletons):**
    - Built shared `LibraryCompactToolbar` (`48.dp` single row: full-surface `BasicTextField` with `decorationBox` & `ImeAction.Search`, `48×48` Advanced Filters & Sort button with active numeric badge, `48×48` compact Calendar button with active dot, and inline `تحديد`/`إنهاء` multi-select toggle).
    - Replaced stacked 2nd filter rows with a single Primary Quick Filter Row surfacing 1-tap dismissible `LibraryActiveSecondaryChip` indicators first whenever any non-default sort/date/time/flat-list filter is active, backed by a collapsed-by-default concentric `20/8/12` `LibraryAdvancedFilterTray` (`AnimatedVisibility` with `defaultSpatial`/`fastSpatial` + `fastEffects`).
    - Slimmed `EventsCompactTodaySummaryStrip` and moved it inside `EventsPage`'s `LazyColumn` (`item(key = "ev_today_summary", contentType = "ev_summary_strip")`) while keeping it mounted above the empty-filter state when a `0`-count Today metric is tapped.
    - Updated `SkeletonSystem.kt` (`EventsListSkeleton`, `RecordingsGridSkeleton`, `FacesListSkeleton`, `SettingsFieldsSkeleton`) 1:1 for zero layout shift with RTL Shimmer, and added `HeaderAndFilterStateTest.kt`.
- **Before vs. After Space & Profiler Comparison (Live Android 15 Emulator `127.0.0.1:16416`, `1080×2400 @ 420dpi`):**
  - **`EventsPage` first day header (`اليوم •`):** `1317 px` (`502 dp`) → **`912 px` (`347 dp`)** (freed **`405 px` / `154 dp`**; 4 full event cards visible above the fold; compact summary strip scrolls away on scroll).
  - **`RecordingsPage` first day header (`اليوم •`) & first card label:** `1112 px` (`424 dp`) → **`717 px` (`273 dp`)** (freed **`395 px` / `150 dp`**, 35.5% top-chrome reduction; 6 full thumbnail cards visible above the fold).
  - **`SecurityHubPage` 3-tab switcher (`الوجوه`):** `689 px` → **`467 px`** (freed **`222 px` / `85 dp`**).
  - **`gfxinfo` & `meminfo`:** Janky frames `7.63%` → **`6.18%`**, `p50 = 7ms`, `p99 = 400ms` → **`150ms`**, `TOTAL PSS = 240,938 KB` → **`143,513 KB`**, `WebViews: 0`, cold start `1463ms`.
- **Cycle 5 & Cycle 6 Independent Code Review (`72813615`) & Final Verification:**
  - Visually verified all 9 real PNG screenshots across Light (`WindowsLightPalette`) & Dark (`ObsidianDarkPalette`) modes + `InstantMotionScheme` toggle + active chip dismissal.
  - Resolved **all 1 Critical** (`AnimatedContent` keyed strictly on `AppPage` with `EnumMap` snapshot cache eliminating same-page fade-from-blank flashes), **all 4 Important** (`BasicTextField` `decorationBox` + `ImeAction.Search` + TalkBack semantics, `TopHeaderContext.isLoading` RTL `SkeletonTextLine` replacing raw loading strings, persistent `EventsCompactTodaySummaryStrip` on 0-count Today filters, and `headerRefreshRunning` concurrency guard), and **all 7 Minor** findings (hoisted sort option constants, removed dead `RecordingsViewSnapshot` fields, `Int` primitives replacing `IntArray`, `TextOverflow.Ellipsis`, `Role.Button` semantics, `pagerState.currentPage` header sync, expanded unit test coverage).
  - **Fresh Final Verification (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `93 / 93` JVM unit tests passing across 9 suites, `PROTO_LOCK_DIFF = 0`, `ADDED_RAW_ALERT = 0`, `ADDED_RAW_SPIN = 0`)**; post-review emulator smoke verified `C6_LIVE_SAFE=True`, `C6_ZERO_METRIC_STRIP_PERSISTS=True`, `C6_UNTOGGLED_RESTORED=True`, `C6_SEARCH_DECORATIONBOX_FOCUS=True`, tapped Top Bar **"إنهاء الجلسة"** (`164,310`), `WebViews: 0`, `0` app `logcat *:E` errors.

## Release v3.33.0 (Build 44) — Unified Contextual Header & Compact Filter Redesign Release
- **Status:** `DONE`
- **Version & Build Artifacts:**
  - `android-app/app/build.gradle.kts`: Bumped to **`versionCode = 44`**, **`versionName = "3.33.0"`**; generated `RELEASE_NOTES_v3.33.0.md` + `checksums.txt` in gitignored `android-app/app/build/outputs/apk/debug/`:
    - `app-arm64-v8a-debug.apk` (`78.06 MB`, `81847231` bytes) — `0bf615f3c78943641fd838ef4fac92af614c403f177fae06d072ebd0793eb412`
    - `app-armeabi-v7a-debug.apk` (`68.16 MB`, `71469487` bytes) — `0f365fa18551258bf97689ca83c82c89fd9e4180fe66959ade7a3d172e955160`
    - `app-x86_64-debug.apk` (`81.85 MB`, `85822307` bytes) — `db496e469a15d98a2caa1695fe7741b29b0ca4fd48a58de9d9b165128f0c178f`
- **Verification Evidence:**
  - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `93 / 93` JVM tests across 9 suites passing, `0` failures, `PROTO_LOCK_DIFF = 0`)**.
  - **Repository Hygiene Scan (`203` tracked files):** `BAD_TRACKED = 0`, `REAL_SECRET_HITS = 0`.
  - **Live Emulator Verification (`127.0.0.1:16416`, `x86_64`):** `INSTALL=Success`, `versionCode=44`, `versionName=3.33.0`, cold start `1358ms`, `SAFE_STANDBY=True`, `HEADER_SHOWS_V333=True`, `UPDATES_TAB_V333=True`, `BUILD44=True`, tapped Top Bar **"إنهاء الجلسة"** (`164,310`), `WebViews: 0`, `FATALS = 0`.

## Performance & Data-Efficiency Rescue Track (10 Cycles — Starting from `c95e282`)
### Cycle 1 — Comprehensive 5-Scenario Baseline & Root Cause Audit (`PERF_DATA_AUDIT.md`)
- **Status:** `DONE`
- **Live Emulator Baseline (`127.0.0.1:16416`, `1080×2400 @ 420dpi`):**
  - **Cold Start:** `1634 ms`, `Janky 28.12%`, `p50/p90/p95/p99 = 5 / 400 / 950 / 1100 ms`, `Slow UI = 9`, `Net = 75.4 KB`, `PSS = 133,151 KB`, `Threads = 48`, `WebViews = 0`.
  - **20× Tab Switching:** `663 frames`, `Janky 7.39%`, `p50/p90/p95/p99 = 6 / 18 / 36 / 200 ms`, `Slow UI = 46`, `Missed Vsync = 25`, `High Input = 183`, `Net = 47.8 KB`, `Native Heap` +14.6 MB (`11.6 -> 26.3 MB`).
  - **Dialogs / Menus / Filter Trays:** `229 frames`, `Janky 4.80%`, `p95 = 23 ms`, `p99 = 53 ms`, `Slow UI = 10`, `High Input = 57`, `Net = 176.5 KB`.
  - **Video Open & Playback:** `120 frames`, `Janky 3.33%`, `p99 = 44 ms`, `Net = 49.2 KB`, `PSS = 137,016 KB`.
  - **60s Idle (Safe Standby):** `Net = 77.3 KB / min` (~4.6 MB/hr), `Threads = 47 -> 38`, `WebViews = 0`, tapped `إنهاء الجلسة`.
- **Root Causes Documented in `PERF_DATA_AUDIT.md`:** 14 `P0`, 7 `P1`, and 2 `P2` confirmed line-by-line root causes across Networking/Caching, Video Playback, Compose Recomposition, Dialogs/Menus, and ANR Path A.

### Cycles 2–10 — Full Performance & Data-Efficiency Implementation, Profiling, `AGENTS.md` §6 & Final Review (`c95e282..HEAD`)
- **Status:** `DONE`
- **Summary of Architectural Fixes Implemented:**
  - **Cycle 2 (Zero-Waste Data Budget & Caching):** Added pure-Kotlin `DataBudgetPolicy.kt` (`DataBudgetDecisions`, `TtlValueCache`, `NegativeResultCache`, `InFlightCoalescer`) + `DataBudgetPolicyTest.kt`; added cached per-host/fingerprint TLS pooling in `LanTlsTrust.kt`; enforced `repeatOnLifecycle(STARTED)` & off-LIVE polling relaxation in `MainActivity.kt`; stopped `TuyaPulsarClient.kt` / `AlertMonitorService.kt` from overriding `cloudPollSeconds == 0` into 15s wakeups + added SSE exponential backoff; gated LAN `FaceSyncManager.kt` on SHA-256 hash delta + 6h cooldown + 30m failure backoff; added `ETag`/`If-None-Match` (`304 Not Modified`), unmetered gate, and pre-`checksums.txt` semver check in `AppUpdateDownloader.kt`; persisted `TuyaAlarmSnapshotClient.kt` unsupported windows on disk; prioritized `"sd"` on headless bursts in `NativeHeadlessWebRtcClient.kt` (retaining HD hardware-wake fallback) and skipped redundant doorbell WebRTC bursts after fast snapshots in `DoorbellCallCoordinator.kt`; added encrypted persistent disk thumbnail cache + server-scoped keys (`DoorRepository.thumbnailCacheKey`) + `LocalMediaStore.dataVersion` O(1) short-circuit.
  - **Cycle 3 (Video Playback & Data Rescue):** Added `VideoChunkCacheEngine.kt` (`SparseDiskVideoCache`: 256 KB aligned chunks, 80 MB LRU, 64 MB cap on `200 OK`, 32-stripe locks + `ConcurrentHashMap` refcounted `activeCounts` + `PinnedCompleteFile`) + `VideoChunkCacheEngineTest.kt`; upgraded `EncryptedVideoMediaDataSource` to 16-chunk LRU + reusable buffer; wired `RemoteLanVideoMediaDataSource` with non-blocking IO-dispatched `abortActiveIo()` (`videoAbortScope`) + `networkLock` + pinned export/share; moved `MediaPlayer.setDataSource`/`stop`/`release`/`close` strictly off Main Thread with single-owner `releaseNativeVideo()` (`cancelAndJoin` + synchronous listener clear); eliminated duplicate parallel `MediaMetadataRetriever` on open.
  - **Cycle 4 & Cycle 5 (Zero-Jank Tab Switching & All 5 Pages):** Migrated `SkeletonSystem.kt` to zero-allocation `ModifierNodeElement` (`RtlShimmerElement` / `RtlButtonShimmerElement`) with idle fast-path, Snapshot-backed `progressState`, and offscreen `!pageVisible` static placeholders (0% idle GPU); enforced constant `50.dp` `TopAppHeaderCard` Row 1 + `.using(null)`; isolated `TopHeaderHost`, `FloatingDockHost`, `LiveAiOverlayCanvas`, `CameraRebootOverlayHost`, `LazyKeepAlivePageHost` (`HorizontalPager(beyondViewportPageCount = 4)` + `visitedPages`), and `snapshotFlow` so tab switches trigger 0 root `SmartDoorCamRoot` recompositions and 0 repeat tab creations; converted `SettingsPage` to keyed `LazyColumn`; seeded Frame-0 `TabViewSnapshotCache` (full O(N) hash + `dataVersion` + `filterTimeKey`); removed misapplied `@Immutable` on collection snapshots; short-circuited empty selection maps.
  - **Cycle 6 & Cycle 7 (Instant Dialogs/Trays & ANR Path A Elimination):** Decoupled `LibraryAdvancedFilterTray` as GPU-only overlay (`shadowElevation = 0.dp`, `verticalScroll`, non-semantic `detectTapGestures`) over scrim; isolated `RecordingRenameDialog` form state; migrated face-picker dialogs to `LazyColumn` and `ArabicMonthCalendarDialog` to lightweight `Box` cells; added `PersonProfileScreen` Frame-0 seed + gallery skeleton + parallel `loadPersonProfileData` and removed per-tile live blur; offloaded cold-start `SharedPreferences`, Keystore, `WorkManager`, `AppUpdateDownloader.hydrateSavedMeta`, and `AlarmManager`/`PowerManager`/`BiometricManager` Binder IPCs to `Dispatchers.IO`; staggered cold-start ONNX/face-cache warmups past first frame.
  - **Cycle 9 (`AGENTS.md` §6 Codification):** Codified permanent §6 performance, zero-jank UI, data-budget, caching, and native media concurrency rules in `AGENTS.md` (renumbering GitHub Push & Release Publishing cleanly to §7 and updating Quick Trigger Matrix while preserving §1–§5 and all 20 curated skills intact).
  - **Cycle 7 Mid-Track (`4efe97f6`) & Cycle 10 Final (`5433ed3e`) Independent Code Reviews:** Resolved 100% of all Critical, Important, and Minor findings (including `ConcurrentHashMap` in `SparseDiskVideoCache`, `TRIM_MEMORY_*` level thresholds in `LocalMediaStore`, server-scoped `deleteMedia` thumb invalidation, `MediaPreviewDialog` superseded-player error guard, and `AppUpdateDownloader` coalesced `CHECKING` guard).
- **Before vs. After Live Emulator Verification (`127.0.0.1:16416`, Android 15, `1080×2400 @ 420dpi`, `UID=10067`):**

| Scenario | Metric | Cycle 1 Baseline | Cycle 8 Post-Fix | Improvement |
| :--- | :--- | :---: | :---: | :---: |
| **1. Cold Start (+6s)** | `TotalTime` / `p90` / `p95` / `p99` | `1634` / `400` / `950` / `1100 ms` | **`1539` / `150` / `650` / `700 ms`** | `p90` **2.67× faster**, `Missed Vsync 7 → 3`, `Frames = 28` (0 idle shimmer) |
| **1. Cold Start (+6s)** | `Net` / `Native Heap` / `WebViews` | `75.4 KB` / `11.6 MB` / `0` | **`54.4 KB` / `9.4 MB` / `0`** | `-28%` net, `-2.2 MB` Native Heap, `SafeStandby = True` |
| **2A. 20× Tab Switch (4 cycles)** | `Janky %` / `p99` / `Missed Vsync` | `7.39%` (49) / `200 ms` / `25` | **`5.01%` (28) / `89 ms` / `5`** | **-43%** janky frames, **`2.25×` faster `p99`**, **-80%** missed vsync |
| **2A. 20× Tab Switch** | `PSS` / `Native Heap` / `Net` | `151.0 MB` / `26.3 MB` / `47.8 KB` | **`127.8 MB` / `18.1 MB` / `29.5 KB`** | **`-23.2 MB` PSS**, **`-8.2 MB` Native Heap**, `-38%` net |
| **2B. 30× Warm Tab Stress** | `Janky %` / `p50/p90/p95/p99` / `Missed Vsync` | — | **`4.51%` / `7/19/24/46 ms` / `1 / 842`** | **`4.35×` faster `p99`** vs baseline, `0.12%` missed vsync |
| **2C. `InstantMotionScheme` 5× Tabs** | `Janky %` / `p50/p90/p95/p99` / `Missed Vsync` | — | **`1.59%` (2) / `8/18/19/22 ms` / `0`** | **`9×` faster `p99`** vs baseline, **`0` missed vsync** |
| **3. Dialogs & Filter Trays (15×)** | `Net` / `p50` / `p90` / `Missed Vsync` | `176.5 KB` / `6 ms` / `17 ms` / `3` | **`40.0 KB` / `7 ms` / `19 ms` / `2 / 550`** | **`-77%` net** across 15× stress cycles; 0 feed layout shift |
| **4. Video Playback (`MediaPreviewDialog`)** | `Net` / `p50` / `p90` / `Threads` | `49.2 KB` (1×) / `5 ms` / `8 ms` / `47` | **`10.5 KB` (3×) / `6 ms` / `10 ms` / `42`** | **`-79%` total (~93%/open)**, 0 MediaPlayer/Surface/thread leaks |
| **5. 60s Idle (Safe Standby)** | `Net` / `Threads` / `WebViews` | `77.3 KB` / `47 → 38` / `0` | **`58.1 KB` / `43 → 43` / `0`** | `-25%` system-wide idle net, flat RAM/threads, tapped `إنهاء الجلسة` |

- **Final Verification Evidence (`verification-before-completion`):**
  - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `102 / 102` JVM unit tests passing across `11` suites, `0` failures)**.
  - **Static Guardrails & Protocol Lock:** `PROTO_LOCK_DIFFS = 0` (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `mobile_player.html`, `rust-app/src/webrtc_mqtt.rs`), `Raw AlertDialog = 0`, `CircularProgressIndicator = 0`, `com.tuya.smart = 0`, `NotificationListenerService = 0`, `0` emojis.
  - **Final Post-Review Emulator Smoke (`127.0.0.1:16416`):** Installed final `app-x86_64-debug.apk`, verified Safe Standby (`WebViews: 0`), cycled all 5 tabs, tapped Top Bar **"إنهاء الجلسة"** `(164, 301)`, verified `FATAL_ANR_ERRS = 0` and crisp Light & Dark screenshots with zero Arabic header clipping.

## Release v3.34.0 (Build 45) — Performance, Zero-Jank UI & Data-Efficiency Release
- **Status:** `DONE`
- **Version & Build Artifacts:**
  - `android-app/app/build.gradle.kts`: Bumped to **`versionCode = 45`**, **`versionName = "3.34.0"`**; updated `README.md`; generated `RELEASE_NOTES_v3.34.0.md` + `checksums.txt` in gitignored `android-app/app/build/outputs/apk/debug/`:
    - `app-arm64-v8a-debug.apk` (`78.15 MB`, `81945535` bytes) — `ab58bb0326536d45feb0c6ac89a8d059daf666f2d0083c4d32c65cd4b12d503e`
    - `app-armeabi-v7a-debug.apk` (`68.25 MB`, `71567791` bytes) — `c8913580212e34a3a7493cc7ec1d20865ea9b806a6b9d2f1018d7d7722260a14`
    - `app-x86_64-debug.apk` (`81.94 MB`, `85920611` bytes) — `8ed0d80fbbae57305c36a9050f713bfb114eb6d984b96f1eaa16bc58dd4ca893`
- **Verification Evidence:**
  - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `102 / 102` JVM tests across `11` suites passing, `0` failures, `PROTO_LOCK_DIFFS = 0`)**.
  - **Live Emulator Verification (`127.0.0.1:16416`, `x86_64`):** `INSTALL=Success`, `versionCode=45`, `versionName=3.34.0`, `SAFE_STANDBY=True`, tapped Top Bar **"إنهاء الجلسة"** `(164, 301)`, `WebViews: 0`, `FATAL_ANR_ERRS = 0`.

## Track 2 — Deep Performance, Background Burst Budget, Event Coalescing & Night-IR Person Accuracy (10 Cycles — Starting from `0ff0fef`)
### Cycle 1 — Baseline Profiling & Root-Cause Audit (`PERF_DATA_AUDIT.md` §3)
- **Status:** `DONE`
- **Live Emulator Baseline (`v3.34.0` / `0ff0fef` on `127.0.0.1:16416`, Android 15):**
  - **Cold Start (+6s):** `1353 ms`, `57 frames`, `Janky 12.28%` (7), `p50/p90/p95/p99 = 18/105/150/750 ms`, `Net = 58.5 KB`, `PSS = 119.4 MB`, `WebViews = 0`.
  - **20× Tab Switching:** `11,687 ms`, `576 frames`, `Janky 6.25%` (36), `p50/p90/p95/p99 = 7/18/24/77 ms`, `Slow UI = 32`, `Net = 29.5 KB`, `PSS = 125.3 MB`.
  - **Dialogs + Menus + Filter Trays (`filter+cal+del+menu`):** `631 frames`, `Janky 5.86%` (37), `p50/p90/p95/p99 = 7/18/25/77 ms`, `Slow UI = 35`, `Net = 109.5 KB`.
  - **Video Playback (`MediaPreviewDialog` ×3):** `164 frames`, `Janky 4.88%` (8), `p50/p90/p95/p99 = 6/10/32/53 ms`, `Net = 7.7 KB`.
  - **60s Idle (Safe Standby):** `Net = 39.7 KB`, `Threads = 48 → 41`, `WebViews = 0`, `EndSession = True`, `LOGCAT_FATAL_ANR = 0`.
- **Confirmed Root Causes (`T2-E1`, `T2-E2`, `T2-V1`, `T2-D1`, `T2-U1`, `T2-U2`):** Documented exact `file:line` root causes for 3-card/3-photo visit duplication (`6:47 م`), Night-IR 2-person shadow misclassification (`6:52 م`), unmetered-vs-cellular headless burst budgeting, and dialog/menu/root recomposition scopes.


### Cycles 2–10 — Data Budget, Video/UI Isolation, Smart Event Coalescing, Night-IR Person Vision, `AGENTS.md` §6 & Final Verification
- **Status:** `DONE`
- **Completed Engineering Changes:**
  - **Cycle 2 (Metered 4G/5G Background Data Budget):** `HeadlessBurstPolicy.kt` (`CELLULAR_MOTION_COOLDOWN_MS = 120s`, `CELLULAR_HOURLY_MOTION_CAP = 6/hr` excluding Doorbell, tightened `5s`/`10s` cellular burst windows, `shouldRunFollowUpBurstAfterInstantSnapshot` skipping redundant daytime 4G/5G follow-up WebRTC bursts after exact-moment snapshots), `HeadlessBurstCoordinator.kt` (rolling 1-hour cellular quota recorded strictly on launched bursts), `AlertMonitorService.kt` (Night-IR aware follow-up gating), and `HeadlessBurstPolicyTest.kt`.
  - **Cycle 3 (Video Preview & SDCV1 Caching):** `SubPages.kt` (`MediaPreviewNativeRefs` non-Snapshot holder eliminating 5 Frame-1 recompositions + `refs.mediaPlayer === mp` stale-listener guards on all 4 `MediaPlayer` callbacks) and `LocalMediaStore.kt` (upgraded `EncryptedVideoMediaDataSource` LRU from `16 → 24` chunks / `1.5 MB` for zero-decrypt looping of 10s clips).
  - **Cycles 4 & 5 (Tab Switch, Dialog, Menu & Tray Scope Isolation):** `MainActivity.kt` (`derivedStateOf` short-circuit on `blockLiveSwipeForSessionGuard` + `mediaPreviewState`/`selectedProfileFaceIdState` strictly inside `DialogOverlayScope` → `0` root recompositions on Safe Standby tab hops & dialog opens), `AppDialogs.kt` (`DialogOverlayScope` + light `SmartActionDialog` elevation `3.dp` Light / `0.dp` Dark), and `SubPages.kt` (deferred `filtersExpandedProvider`/`expandedProvider` lambdas, `DialogOverlayScope` across all `EventsPage` & `RecordingsPage` popups, and extracted `RecordingCardOverflowMenu` isolating 3-dots `DropdownMenu` from `RecordingGridCard`).
  - **Cycle 6 (Visit Event Coalescing & Night-IR Person Vision Accuracy):**
    - `SmartEventAndNightVisionPolicy.kt`: Pure-Kotlin `VisitEventCoalescer` (strict visit-lifecycle scope, in-place `motion → face_known/face_unknown/person_detected/vehicle/door_open` upgrades within `30s`, trailing motion suppression, `10m` silent shadow coalescing) + `NightIrVisionPolicy` (monochrome IR detection `meanLum < 82f || (meanChroma < 3.8f && meanLum < 175f)`, clipped-CDF CLAHE + adaptive gamma `0.54f` LUT, adaptive Night-IR face/unknown thresholds).
    - `LocalMediaStore.kt` & `DoorRepository.kt`: Atomic `pushDoorActionEventAtomic` (snapshot reuse + person enrichment under single `ioLock`), constrained `/media/snapshots/` unreferenced orphan deletion outside `ioLock`, and `PushEventResult.suppressed` gating `SmartNotificationCenter.dispatch`.
    - `ApiClient.kt` & `SubPages.kt`: Added default-off `ServerConfig.saveSilentShadowEvents = false` toggle in Settings -> التنبيهات والمراقبة to stop silent shadow JPEG/card spam.
    - `OnDeviceVisionEngine.kt`, `HeadlessBurstPolicy.kt`, `HeadlessBurstCoordinator.kt`, `EventsEngine.kt`, `SmartNotificationCenter.kt`: Bounded 64-row-strip CLAHE + gamma Night-IR retry bitmap with `alignFace112` & `computeLaplacianSharpness` executed on the enhanced bitmap (`finally` recycled), `unknownConsecutiveStreak >= requiredUnknownStreak`, 4-connected-component `VehicleShadowClassifier` prioritizing upright pedestrians & close-up touching pairs (`aspect <= 1.35`) before wide vehicles (`aspect >= 1.36`) with AGC jump rejection (`|globalMeanShift| > 32`), 2-frame burst confirmation (`ps >= 2`) → `NonFaceAlertDecision.ALERT_PERSON` / `person_detected`.
    - `SmartEventAndNightVisionPolicyTest.kt`: 8 comprehensive pure-JVM regression tests covering `6:47 م` visit coalescing, `6:52 م` Night-IR two-people vs shadow, close-up touching pairs, AGC transients, neutral overcast daylight, non-visit system/scheduled event isolation, and CLAHE LUT monotonicity.
  - **Cycle 7 (Path A ANR Hardening & Mid-Track Review `716d2eb8`):** Fixed 100% of Critical (`C1`–`C3`), Important (`I1`–`I5`), Path A MEDIUM ANR (`AlertMonitorService.onTaskRemoved` / `stopWorkerSafely` off-main-thread teardown), and Minor findings.
  - **Cycle 9 (`AGENTS.md` §6 Codification):** Upgraded `AGENTS.md` §6 to `## 6. Mandatory Performance, Zero-Jank UI, Data-Efficiency & Smart Event Hygiene Rules` (§6.1–§6.5) and added the `§6.5` row in `Quick Trigger Matrix` while keeping §1–§5, §7, and all 20 curated skills intact.
  - **Cycle 10 (Final Independent Review `16abb1f7`):** **`PASS — ZERO CRITICAL / ZERO IMPORTANT`** across `0ff0fef..HEAD` (3 minor polish notes also resolved before final verification).

- **Track 2 Before vs. After Live Emulator Verification (`127.0.0.1:16416`, Android 15, `1080×2400 @ 420dpi`):**

| Scenario | Metric | Cycle 1 Baseline (`0ff0fef`) | Cycle 8 Post-Fix | Improvement |
| :--- | :--- | :---: | :---: | :---: |
| **S1 Cold Start (+6s)** | `TotalTime` / `Janky %` | `1353 ms` / `12.28%` | **`1254 ms` / `9.09%`** | **`-99 ms`**, **`-26%` jank** |
| **S1 Cold Start (+6s)** | `p90` / `p95` / `Missed Vsync` | `105 ms` / `150 ms` / `5` | **`48 ms` / `133 ms` / `4`** | **`p90` `-54%` faster** |
| **S2 20× Tab Switch** | `dur` / `Janky % (frames)` / `Slow UI` | `11,687 ms` / `6.25% (36)` / `32` | **`11,296 ms` / `5.05% (28)` / `26`** | **`-22%` janky frames**, `0` root recomps on Standby |
| **S5C 30× Warm Tab Stress** | `Janky %` / `p50/p90/p95/p99` | — | **`0.62%` (5/803) / `6/7/8/10 ms`** | **`0` Missed Vsync**, `Threads 39 → 39` |
| **S6 `InstantMotionScheme` 10× Tabs** | `Janky %` / `p50/p90/p95/p99` | — | **`1.13%` (3/266) / `7/17/18/22 ms`** | **`0` Missed Vsync**, `instant_ok = True` |
| **S3 Dialogs + Menus + Trays** | `Missed Vsync` / Steady `Janky %`, `p95` | `5` / `5.86% (37)`, `25 ms` | **`2` / `4.25% (27)`, `21 ms`** | **`-60%` missed vsync**, `0` parent card/page recomps |
| **S4 Video Playback (×3)** | `Missed Vsync` / `opened` / `LRU` | `N/A` / `True` / `16` chunks | **`1` / `True` / `24` chunks (`1.5 MB`)** | Zero Frame-1 ref recomps + stale-player guards |
| **S5 60s Idle (Safe Standby)** | `SafeStandby` / `WebViews` / `Threads` | `True` / `0` / `48 → 41` | **`True` / `0` / `48 → 41`** | `Native 21.5 → 20.2 MB`, `EndSession = True`, `FATAL_ANR = 0` |

- **Final Verification Evidence (`verification-before-completion`):**
  - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `111 / 111` JVM unit tests passing across `12` suites, `0` failures)**.
  - **Static Guardrails & Protocol Scope Lock:** `PROTO_LOCK_DIFFS = 0` (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `mobile_player.html`, `rust-app/src/webrtc_mqtt.rs`), `RAW_ALERT_DIALOG = 0`, `RAW_CIRCULAR_PROGRESS = 0`, `TUYA_APP_DEP = 0`, `EMOJIS_IN_MAIN_KT = 0`.
  - **Final Post-Review Emulator Smoke (`127.0.0.1:16416`):** Installed final `app-x86_64-debug.apk`, cold start `1485 ms`, verified `SafeStandby = True`, `WebViews: 0`, tapped Top Bar **"إنهاء الجلسة"** (`EndSessionTapped = True`), `FATAL_ANR_ERRS = 0`.


## Events Timeline Rail & Card Redesign (6 Cycles — Starting from `539f338`)
- **Status:** `DONE`
- **Completed Engineering Changes:**
  - **Cycle 1 (Pure Timeline & Presentation Engine + TDD):** Added `TimelineNodeTone`, `EventTimelineEntry`, `classifyTimelineNodeTone`, `splitTimeClockAndPeriod`, `buildTimelineEntries`, `extractMatchConfidencePct`, `formatCleanEventTitle`, and `formatCleanEventDetails` to `EventsEngine.kt` + 5 unit tests in `EventsTimelineEngineTest.kt`.
  - **Cycle 2 (Zero-Recomposition RTL Timeline Rail & Distinct Day Separators):** Added `EventTimelineRow` (vertical line + colored soft-halo nodes drawn strictly inside `Modifier.drawBehind`, `0` recompositions, `0` `IntrinsicSize.Min`, `42.dp` tabular clock rail + `18.dp` track) and `EventTimelineDaySeparator` (`18.dp` breathing break + Arabic date pill + count badge + hairline divider + `"تحديد اليوم"` across both grouped and flat modes, properly respecting `groupByDay` under `EventsSort.PRIORITY`). Moved Jump-to-Top FAB to `Alignment.BottomEnd` so it never overlaps the right-side timeline rail.
  - **Cycle 3 (Redesigned `EventRowCard`, Independent `EventPersonIdentityChip` & Compact Actions):** Removed clock time and `"اضغط لمعاينة الصورة"` / `"اضغط لتشغيل الفيديو"` from cards; enlarged card (`18.dp` radius, `11.dp` pad) and clean event photo (`98.dp × 80.dp`, removed `PersonProfileBadgeOverlay` from `EventRowCard` while keeping `RecordingsPage` intact); moved Delete button to Top-End corner (`48.dp` touch target with `32.dp` min title box clearing `EventPersonIdentityChip` cleanly with zero hitbox overlap); added clickable `EventPersonIdentityChip` (circular `29.dp` avatar + name + role + match `%` + chevron -> `PersonProfileScreen`) eliminating triple text repetition; moved compact `"تصحيح الشخص"` / `"شخص جديد"` / `"دمج"` pills into the bottom `FlowRow` beside relative time; upgraded `ActiveCorrectionPolicy.reattributeEventsPure` in `PersonProfileEngine.kt` to promote `person_detected` cleanly to `face_known` (`"info"`).
  - **Cycle 4 (1:1 RTL Shimmer Skeleton):** Updated `EventRowCardSkeleton`, `EventsListSkeleton`, and `LoadMoreSkeletonFooter(EVENTS_LIST)` in `SkeletonSystem.kt` to mirror the exact `42.dp + 18.dp` RTL timeline rail, `drawBehind` line/node, day separators, and enlarged `98.dp × 80.dp` card (`shadowElevation = 0.dp`, Zero Layout Shift).
  - **Cycles 5 & 6 (Visual Verification, Independent Code Review `fa459ace` & Fresh Build):** Resolved 100% of reviewer findings (3 Important + 5 Minor); verified Light & Dark screenshots and multi-select mode on Android 15 emulator (`127.0.0.1:16416`):
    - **8× Rapid Scroll Fling (`dumpsys gfxinfo`):** **`3.75%` Janky (6/160 frames), `p50/p90/p95/p99 = 18 / 22 / 30 / 38 ms`, `Missed Vsync = 0`**, `Native Heap = 14.3 MB`, `WebViews = 0`.
    - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `116 / 116` JVM unit tests passing across `13` suites, `0` failures)**.
    - **Guardrails & Camera Safety:** `PROTO_LOCK_DIFFS = 0`, `RAW_ALERT_DIALOG = 0`, `RAW_CIRCULAR_PROGRESS = 0`, `TUYA_APP_DEP = 0`, `EMOJIS_IN_MAIN_KT = 0`, `SafeStandby = True`, `NoTapPreviewCopy = True`, `ClockInsideCard = 0`, `EndSessionTapped = True`, `FATAL_ANR = 0`.


## Global Concise One-Line Arabic UI Copy & Zero-Jargon Cleanup (Starting from `9b0fd61`)
- **Status:** `DONE`
- **Completed Changes:**
  - **Display-Time Event Copy Condenser (`EventsEngine.kt`, `SubPages.kt`):** Upgraded `formatCleanEventTitle` and `formatCleanEventDetails` to normalize both new and legacy persisted events into crisp, single-line, jargon-free Arabic descriptions (`"صورة من البث المباشر"`, `"مقطع فيديو محفوظ"`, `"حركة خفيفة بدون إشعار"`, `"تم تحديث الاتصال بالكاميرا"`, `"حركة قرب الباب"`, `"الحماية الليلية (00:00 – 05:30)"`, `"العودة للوضع النهاري"`), and enforced `maxLines = 1, overflow = TextOverflow.Ellipsis` on `EventRowCard` descriptions.
  - **App-Wide Copy & Zero-Jargon Sweep:** Shortened verbose explanations and eliminated technical jargon (`KB`, `AES-256-GCM`, `SHA-256`, `HTTP`, `mqe.tuyaeu.com`, `Message Service`, `Tuya IoT Platform`, `4G / Relay`, `0 جلسات خاملة`, `~1.5 MB`, `Android 12–15`, `بدون كمبيوتر`, `النوابض الفيزيائية`, `تفريغ جلسات`) across `DoorRepository.kt`, `OnDeviceVisionEngine.kt`, `HeadlessBurstCoordinator.kt`, `AlertMonitorService.kt`, `SmartEventAndNightVisionPolicy.kt`, `SmartNotificationCenter.kt`, `DoorbellCallCoordinator.kt`, `SubPages.kt`, `SettingsDoorbellCallCard.kt`, `TuyaPulsarClient.kt`, `SettingsUpdatesTab.kt`, and `AppUpdateDownloader.kt`.
  - **Permanent Rule Codification (`AGENTS.md` §8):** Added permanent rule `## 8. Mandatory Concise One-Line Arabic UI Copy & Zero-Jargon Standard` so all future screens, cards, settings, dialogs, and event logs follow this standard automatically.
  - **Fresh Verification (`subst S:` + Android 15 Emulator `127.0.0.1:16416`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `117 / 117` JVM unit tests passing across `13` suites)**, `PROTO_LOCK_DIFFS = 0`, 8× fling scroll **`1.21%` Janky (`2/165` frames, `p95 = 20ms`, `Missed Vsync = 0`)**, verified Light & Dark screenshots visually, `SafeStandby = True`, `EndSessionTapped = True`, `WebViews = 0`, `FATAL_ANR = 0`.


## Samsung One UI Incoming Doorbell Call Redesign (6 Cycles — Starting from `18f22c3`)
- **Status:** `DONE`
- **Completed Engineering Changes:**
  - **Cycle 1 (Pure Circular Drag, Volume-Mute & Default-Muted Mic Engine + TDD):** Added `CircularDragEvaluation`, `SAMSUNG_DRAG_TRIGGER_THRESHOLD = 0.82f`, `DOOR_OPEN_HOLD_MS = 650L`, `ANSWER_STARTS_MIC_MUTED = true`, `evaluateCircularDrag`, `shouldInterceptVolumeKey`, `muteByVolumeKey`, `resolvePostAnswerMicMuted`, and `Ringing.mutedByVolumeKey` in `DoorbellCallEngine.kt`; added tamper-resistant `IntentSecurityPolicy.validateDoorbellAnswerWithMicPolicy` in `SecurityPolicies.kt` and JVM regression tests in `DoorbellCallEngineTest.kt` + `DoorbellCallInfrastructureTest.kt`.
  - **Cycle 2 (Samsung One UI Layout & Zero-Recomposition Circular Drag Rings):** Added centered vector icons `AppIcons.MicOff`, `AppIcons.Phone`, and `AppIcons.PhoneOff` in `AppIcons.kt`; rebuilt `DoorbellCallActivity.kt` with a compact single-line top status header (with isolated 1s `DoorbellRemainingCountdownText`), bold upper-third Visitor Name + Role/Match `%` capsule ABOVE the elevated circular visitor photo (`SkeletonBox(darkStage = true)` + clean vector fallback avatar + `0.dp` skeleton shadow), generous airy spacing, and `SamsungCircularDragButton` (`66.dp` button inside `96.dp` layout box with unclipped `160.dp` expanding target ring drawn strictly in `drawBehind` and translated in `graphicsLayer` at **0 recompositions/frame**, opposing fade via `effects` spec, spatial snap-back on `< 82%` early release, `key(ringing.callId)` gesture isolation, synchronous single-owner multi-touch claim, TalkBack `semantics { onClick }`, and bottom row wrapped exclusively in `LayoutDirection.Ltr` so Green Answer stays Physical Left and Red Decline stays Physical Right).
  - **Cycle 3 (Hardware Volume-Key Mute & Pocket-Safe `"فتح الباب"` Pill):** Removed on-screen `"كتم الرنين"` button; intercepted `KEYCODE_VOLUME_UP` / `KEYCODE_VOLUME_DOWN` in `DoorbellCallActivity.dispatchKeyEvent` -> `DoorbellCallCoordinator.muteByVolumeKey` (idempotent, guarded against stale/terminated zombie CallStyle notifications, preserves OS volume, displays `"تم كتم الرنين • أزرار الصوت"` below photo); added centered `HoldToOpenDoorPill` (`650ms` RTL `drawBehind` progress fill, slide-off & disable abort guards, `.rtlButtonShimmer(busy)`, full `DoorSecurityGate` + `AppLockManager` enforcement).
  - **Cycle 4 (Privacy-by-Default Post-Answer Muted Mic & Live Toggle):** Wired `EXTRA_START_MIC_MUTED = true` in `DoorbellCallActivity.kt` and `SmartNotificationCenter.kt` (`"الرد"` fallback label); enforced `talking = false` upon answering in `MainActivity.kt` (including safe JS guard `typeof talking !== 'undefined' && talking && window.__toggleTalk`); added prominent `48.dp` `LiveMicControlStrip` (`"المايك مغلق — اضغط للتحدث"` with `AppIcons.MicOff` -> `"المايك نشط — جارٍ التحدث"` with `AppIcons.Mic`) and automatic reset inside `terminateSessionImmediately()`.
  - **Cycles 5 & 6 (Emulator Verification, Independent Code Review `cf174e80` & Fresh Build):** Resolved 100% of independent reviewer findings (`0` Critical, `5` Important, `6` Minor); visually verified Light & Dark screenshots, hardware volume mute (`Volume Down` / `Volume Up`), short drag snap-back (`< 82%`), full drag Answer & Decline (`>= 82%`), and `650ms` hold-to-open guard on Android 15 emulator (`127.0.0.1:16416`):
    - **Build & JVM Unit Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `119 / 119` JVM unit tests passing across `13` suites, `0` failures)**.
    - **Performance & Memory (`dumpsys gfxinfo` / `meminfo`):** **`1.88%` Janky (`21/1117` frames, `p50 = 6ms`, `p90/p95 = 18ms`)**, **`TOTAL PSS = 126 MB`**, **`WebViews = 0`**.
    - **Guardrails & Camera Safety:** `PROTO_LOCK_DIFFS = 0`, `RAW_ALERT_DIALOG = 0`, `RAW_CIRCULAR_PROGRESS = 0`, `TUYA_APP_DEP = 0`, `EMOJIS = 0`, `SafeStandby = True`, `EndSessionTapped = True`, `LOGCAT_FATAL_ANR = 0`.


## Release `v3.35.0` (Build 46) — Samsung One UI Doorbell Call, Instant Visitor Photo, Events Timeline & Night-IR Vision
- **Status:** `DONE` (Published at `https://github.com/khalilkorichi/SmartDoorCam/releases/tag/v3.35.0`)
- **Included Commits since `v3.34.0` (`0ff0fef`):**
  - `0dda655` + `539f338`: Performance hardening, cellular burst budget, visit event coalescing, Night-IR person detection & `AGENTS.md` §6.
  - `9b0fd61`: `EventsPage` RTL timeline rail, day separators, clean photo cards, independent Person Identity Chip & 1:1 RTL shimmer skeleton.
  - `18f22c3`: Global concise 1-line Arabic UI copy, zero-jargon cleanup & `AGENTS.md` §8.
  - `6cedf49`: Samsung One UI incoming doorbell call redesign (360° circular drag Answer/Decline, hardware volume-key mute, pocket-safe 650ms hold-to-open Door pill, privacy-by-default muted mic & `LiveMicControlStrip`).
  - `a414f41`: Instant zero-wait visitor photo render (photo-first progressive publish before ONNX/disk/IPC, `RGB_565` `480px` decode, keep-alive TLS reuse, first WebRTC frame instant emit).


## RecordingsPage Card Polish & Thumbnail De-Cluttering (3 Cycles — Starting from `080599c`)
- **Status:** `DONE`
- **Completed Engineering Changes:**
  - **Cycle 1 (Pure Title/Metadata Engine, `RecordingGridCard` Cleanup & JVM Tests):**
    - Added `RecordingCardTitleSpec`, `RecordingCardMetaParts`, `resolveCardTitle`, and `resolveCardMetaParts` in `RecordingsEngine.kt` (supporting `known_*`, `face_*`, and attributed `unknown_*` -> actual person name with `isPersonLink = true`, while strictly preserving non-face titles like `"فتح الباب"`, `"غلق الباب"`, `"لقطة صورة"`, `"تسجيل يدوي"`, and user custom titles; also enabled search-by-person-name in `filterAndSort`).
    - Completely removed `PersonProfileBadgeOverlay` from `RecordingGridCard` thumbnails and deleted the now-unused composable from `SubPages.kt`.
    - De-cluttered thumbnails: removed `"صورة"` badge on static photos (top-start badge renders **only** for videos), kept only the single lightweight 12h clock pill at top-end, and removed `"منذ ساعة"` from over the bottom of the thumbnail—merging relative time + size (`منذ ساعة • 34 KB`) into the single-line bottom metadata row with zero `"صورة"` repetition.
    - Rendered linked person names inside a calm, independently clickable emerald chip (`AppIcons.FaceScan` + single-line ellipsized name + `AppIcons.ChevronLeft` -> `PersonProfileScreen`) inside a constant-height `32.dp` title row for pixel-identical 2-column card heights, while tapping the thumbnail/card opens `MediaPreviewDialog`.
    - Upgraded the isolated `RecordingCardOverflowMenu` (`⋮`) button (`AGENTS.md` §6.2 — 0 card/grid recompositions) to a crisp `32.dp` bordered `surface2` pill with high-contrast icon, and clamped `LocalMinimumInteractiveComponentSize` to `34.dp` on the quick filter strip + `0.dp` first day-header top padding to tighten the vertical gap above the grid.
    - Added JVM unit tests in `TimelineAndZoomTest.kt` (`recordingsEngine_replacesKnownFaceTitleWithPersonNameAndPreservesOtherTitles`).
  - **Cycle 2 (1:1 RTL Skeleton Sync & Live Android 15 Emulator Verification):**
    - Synced `RecordingGridCardSkeleton` & `RecordingsGridSkeleton` in `SkeletonSystem.kt` (`32.dp` title row + `32.dp` menu placeholder, `9.dp` spacing, `0.dp` top pad, `shadowElevation = 0.dp`, Zero Layout Shift).
    - Visually & interactively verified on MuMuPlayer Android 15 (`127.0.0.1:16416`) in **Light & Dark modes**: unobstructed thumbnails, clickable person name (`قويدر بن ناصر باي`) opening `PersonProfileScreen`, thumbnail tap opening `MediaPreviewDialog`, equal 2-column card heights, crisp `⋮` overflow menu, tightened top spacing, smooth scrolling (`Janky frames: 7/136 = 5.15%`, `p50 = 10ms`), Safe Standby (`WebViews = 0`), Top Bar `"إنهاء الجلسة"` tapped, and `LOGCAT_APP_ERRS = 0`.
  - **Cycle 3 (Independent Code Review `92626632`, Fixes & Fresh Verification):**
    - Resolved all 3 Important findings + minor polish nits: added `rec.personName` to Live timeline `remember` keys (`MainActivity.kt`), wired live `linkedPersonName` into `RecordingRenameDialog` (`SubPages.kt`), wired `resolveCardMetaParts` directly into `RecordingGridCard`, fixed short-name chip chevron alignment & TalkBack double-reading, and aligned `RecordingsGridSkeleton` day header.
    - **Fresh Build & JVM Tests (`subst S:`):** **`BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `123 / 123` tests passing across `13` suites, `0` failures, `0` skipped)**.
    - **Guardrails & Final Emulator Smoke:** `PROTO_LOCK_DIFFS = 0`, `RAW_ALERT_DIALOG = 0`, `RAW_CIRCULAR_PROGRESS = 0`, `TUYA_APP_DEP = 0`, `WebViews = 0`, `TOTAL PSS = 151 MB`, `EndSessionTapped = True`, `LOGCAT_APP_ERRS = 0`.


## Release `v3.36.0` (Build 47) — Compact Colored Alerts, Uniform Event Cards, Doorbell Classification Fix & Clean Recordings Library
- **Status:** `DONE` (Published at `https://github.com/khalilkorichi/SmartDoorCam/releases/tag/v3.36.0`)
- **Build & Verification (`subst S:`):** `BUILD SUCCESSFUL` (`exit 0`, `0` compiler warnings, `123 / 123` JVM unit tests passing across `13` suites, `PROTO_LOCK_DIFFS = 0`).
- **Included Commits since `v3.35.0` (`06caa08`):**
  - `29dd508`: Unified `EventRowCard` height by merging text-only `EventPersonIdentityChip` (no avatar) with icon-only `CompactCorrectPersonIconButton` (`AppIcons.Edit`) on a single row + synced `EventRowCardSkeleton`.
  - `aeb2fce`: Fixed `doorbell_ring` misclassified as a suspicious alert (`EventsEngine`, `DoorbellCallCoordinator`, `SubPages`, `MainActivity`).
  - `080599c`: Compact colored alert cards (icon + title + time only) with 11 expressive semantic color families across `EventsEngine`, `SubPages`, `SkeletonSystem`, and `EventsTimelineEngineTest`.
  - `6296536`: Polished `RecordingsPage` (`RecordingGridCard`) — removed thumbnail badge clutter (`PersonProfileBadgeOverlay`, `"صورة"` on photos, `"منذ ساعة"` over photo), replaced `"وجه معروف"` with clickable person name -> `PersonProfileScreen`, merged relative time + size cleanly in bottom row, upgraded `⋮` overflow button, tightened top spacing, and synced `RecordingsGridSkeleton`.


## Firebase FCM Zero-Knowledge E2EE & Multi-Device Track (12 Cycles — Starting from `76296c5`)
- **Status:** `COMPLETED` (All 12 Cycles completed, 3 independent reviews passed, Dual-Build + Rust + Live Android 15 Emulator verified)
- **Cycle 1 (Deep Audit & Architecture Design):** Audited Android & Rust notification/storage/signaling stacks; authored [FCM_PRIVACY_ARCHITECTURE.md](FCM_PRIVACY_ARCHITECTURE.md) (`SDCM1:` AES-256-GCM wire spec, PII rejection gate, `SDCK1:` PIN-protected family key transfer, 4-phone `MultiDeviceRolePolicy`).
- **Cycle 2 (Conditional Firebase & Telemetry Lockdown):** Updated `.gitignore` to block real `google-services.json`, `firebase-service-account*.json`, `*firebase-adminsdk*.json`, `fcm_e2ee_key*`, and `fcm_devices.json`; added clean `.example` templates; wired `firebase-messaging` ONLY (zero analytics/crashlytics/storage/firestore/AD_ID) with conditional `com.google.gms.google-services` plugin (`BuildConfig.FCM_CONFIGURED`) and explicit manifest telemetry opt-outs.
- **Cycle 3 (`FcmPrivacyEngine.kt` + JVM TDD):** Built pure-Kotlin AES-256-GCM `SDCM1:` codec with strict key allowlist, case-variant & URL smuggling rejection, 90s anti-replay, cross-channel `FcmWakeDedupRegistry`, `MultiDeviceRolePolicy`, and `SDCK1:` PBKDF2-600k key bundle codec, verified with pinned OpenSSL/Kotlin/Rust cross-platform test vector in `FcmPrivacyEngineTest.kt`.
- **Cycle 4 (`SecureCredentialsStore.kt` + `FcmFamilyKeyManager.kt`):** Added Keystore-wrapped `KEY_FCM_E2EE_SECRET` and `KEY_FCM_DEVICE_TOKEN` with dedicated `masterKeyLock` / `fcmKeyLock` / `fcmTokenLock` and `.fill(0)` memory zeroization, plus reactive `FcmFamilyKeyManager` with safe `FirebaseApp` checks, server sync/unregister, and local E2EE self-test.
- **Cycle 5 (`SmartDoorCamMessagingService.kt` + `AndroidManifest.xml`):** Added non-exported (`android:exported="false"`) Data-Only `FirebaseMessagingService` ignoring cleartext `notification` payloads, running token save/sync synchronously on Firebase's worker thread, holding bounded `WakeLock` through `SmartNotificationCenter.dispatchSync`, and routing `ring`/`motion`/`door`/`alert` cleanly per device role without racing active LAN SSE.
- **Cycle 6 (Multi-Device Role Policy & Checkpoint Review #1 `24173ae1`):** Added `deviceRole`/`fcmEnabled`/`fcmRelayUrl` to `ServerConfig`/`AppPrefs`; disabled `TuyaPulsarClient` & competing `HeadlessBurstCoordinator` bursts on `FAMILY_MEMBER`/`HOME_SERVER_CLIENT`; routed `HOME_SERVER_CLIENT` to LAN SSE + local server visitor fetch (`fetchVisitorFromHomeServer` with cellular fast-fail & single-event attribution); resolved 100% of Checkpoint Review #1 findings (`3` Critical, `5` Important, `4` Minor). Committed at `2f07c80`.
- **Cycles 7 & 8 (Rust FCM HTTP v1 Broadcaster, `--fcm-relay-only` & Checkpoint Review #2 `24a8aad1`):** Built pure-Rust `rust-app/src/fcm.rs` (`ring` AES-256-GCM + RS256 OAuth2 JWT + Windows/proxy CA TLS + `https_only` + no-redirect + `401` cache invalidation/retry + strict `UNREGISTERED` dead-token pruning + disk-first serialized persistence + volatile memory zeroization), wired authenticated + rate-limited `/api/fcm/{status,register,unregister,key,test}` in `server.rs`, added quota-safe 1-call `poll_trigger_shadow_only` + `--fcm-relay-only` (`SDC_FCM_RELAY_ONLY=1`) + `SDC_ALLOWED_HOSTS` + optional `gui` Cargo feature (`--no-default-features` for headless Linux/RPi), authored [FCM_SETUP_GUIDE.md](FCM_SETUP_GUIDE.md), resolved 100% of Checkpoint Review #2 findings (`0` Critical, `8` Important). Committed at `3752d79`.
- **Cycle 9 (Settings FCM & Multi-Device UI Card + Skeleton):** Built isolated leaf `SettingsFcmFamilyCard.kt` (`DeviceRoleSelector` with concentric `20/8/12` radii, Zero-Knowledge privacy banner, Keystore fingerprint/token status, `ReAuthGateDialog`-gated PIN sharing with `copySensitiveToClipboard` check, `SmartActionDialog` import/export with IME scroll & clipboard paste, validated `fcmRelayUrl` collapsible editor, camera-free local `SDCM1:` E2EE wake self-test launching `DoorbellCallActivity`), added `SettingsFcmStatusSkeleton` (`Zero Layout Shift`), and wired role/toggle persistence + background register/unregister in `SubPages.kt` & `MainActivity.kt`.
- **Cycle 10 (Dual-Build, Security Audit & Live Android 15 Emulator):** Verified clean build & JVM tests both WITHOUT (`BuildConfig.FCM_CONFIGURED == false`) and WITH temporary mock `google-services.json` (`BuildConfig.FCM_CONFIGURED == true`, `processDebugGoogleServices` executed, `AD_ID = 0`, mock file immediately deleted); verified Light Mode, Dark Mode (`ObsidianDarkPalette`), `InstantMotionScheme`, role switching, Keystore key generation (`B5A99698`), local E2EE self-test launching `DoorbellCallActivity`, `gfxinfo` (`p50=18ms`, `p90=27ms`), `meminfo` (`85.5 MB PSS`, `WebViews = 0`), Safe Standby + Top Bar `"إنهاء الجلسة"`, and `LOGCAT_APP_ERRS = 0`.
- **Cycle 11 (`AGENTS.md` §9 Permanent Privacy & Multi-Device Rules):** Codified permanent §9 (Zero-Knowledge `SDCM1:` `< 2 KB` `"sdcm"` data-only wake, Zero Google Telemetry/Cloud Media, Secret Isolation/Conditional Build, `MultiDeviceRolePolicy`) and updated the `Quick Trigger Matrix`.
- **Cycle 12 (Final Independent Review `f1752089` & Fresh Final Verification):** Resolved 100% of Final Independent Review findings (`2` Critical, `7` Important, plus minor polish): hardened reverse-proxy token isolation (`relay_only` returns `404` on `/` & `/player`, never injects `__SDC_BOOT_TOKEN__` behind proxy headers or non-loopback `Host`, `SDC_ALLOWED_HOSTS` portless reverse-proxy allowlist + unit test), aborted blocked LAN SSE off Main Thread on `ACTION_WAKE_IMMEDIATE` so switching away from `HOME_SERVER_CLIENT` takes effect immediately, generalized active LAN SSE wake dedup, wired `unregisterFromServer` & role re-sync, enforced `SecurityCrypto.isAllowedServerUrl` on manual & imported relay URLs, sanitized Rust & Android sync/test error strings to clean Arabic, isolated dialogs in `DialogOverlayScope`, added neutral pre-hydration `SkeletonPill` & stable non-dimmed busy shimmer buttons, fixed `AGENTS.md` §9.1 `"sdcm"` wire key, and verified cross-platform Linux `dpapi.rs`/`Cargo.toml` hygiene.
  - **Fresh Final Verification:** Android `subst S:` `BUILD SUCCESSFUL` (`exit 0`, `0` warnings, `129 / 129` JVM tests across `14` suites); Rust `cargo check`, `cargo check --no-default-features`, and `cargo test` (`13 / 13` passing, `0` warnings); Static Guardrails (`PROTO_LOCK_DIFFS = 0`, `TRACKED_SECRETS = 0`, `MERGED_AD_ID_COUNT = 0`, `RAW_ALERT_DIALOG = 0`, `RAW_CIRCULAR_PROGRESS = 0`, `TUYA_APP_DEP = 0`); Final Android 15 Emulator Smoke (`FINAL_SAFE_STANDBY = True`, `WebViews = 0`, Top Bar `"إنهاء الجلسة"` tapped, `FINAL_LOGCAT_APP_ERRS = 0`).

## Release `v3.37.0` (Build 48) — Zero-Knowledge E2EE Firebase FCM & Multi-Device Role Policy
- **Status:** `RELEASED` (`v3.37.0` published at `https://github.com/khalilkorichi/SmartDoorCam/releases/tag/v3.37.0`, `main = eb62146`).

## Release `v3.37.1` (Build 49) — One-Tap Primary Family Key Sync, Loopback Guard & Remote Real Wake Test
- **Root Causes Resolved from Live Multi-Device Testing:**
  1. Upgraded running PC desktop server `D:\كميرا\smart-door-cam.exe` from stale `12/7/2026` build to fresh FCM HTTP v1 release build (`project=smartdoorcam-a27d6`, `/api/fcm/*` live on port `8787`).
  2. Prevented default `http://127.0.0.1:8787` loopback URLs from being bundled into `SDCK1:` key exports or overriding LAN `serverUrl` in `ServerConfig.effectiveFcmRelayUrl()`.
  3. Made `PRIMARY` phone's **«مزامنة التسجيل»** button automatically push the Keystore family E2EE key (`POST /api/fcm/key`) over authenticated TLS alongside device token registration, and added a 1-tap **«اختبار إيقاظ حقيقي لجميع الهواتف عبر الخادم»** (`POST /api/fcm/test`) button in `SettingsFcmFamilyCard.kt`. Published at `https://github.com/khalilkorichi/SmartDoorCam/releases/tag/v3.37.1`.

## Release `v3.38.0` (Build 50) — 100% Rust/PC-Independent Cloudflare Worker Zero-Knowledge FCM Relay
- **Zero-Knowledge Cloudflare Worker (`cloudflare-fcm-relay/`):**
  - Pure Web Crypto ES Module Worker (`src/worker.js`) running 24/7 on Cloudflare Workers Free Tier (`$0/mo`), 100% independent of Rust & PC:
    - Mode A (`POST /api/fcm/wake`): PRIMARY phone encrypts `SDCM1:` locally inside Android Keystore and sends ONLY opaque `{"sdcm":"SDCM1:...","exclude_token":"..."}` — **even Cloudflare never sees names, photos, URLs, or event types**.
    - Mode B (`scheduled` Cron fallback): Optional 1-min Tuya shadow check (official Tuya endpoint allowlist, isolate-memory OAuth token with `code=1010` refresh, zero media fetch) for 24/7 delivery even if PRIMARY phone & PC are off.
    - Per-device KV keys (`fcm_dev_v1:<sha256>`), `SDCW1:` AES-256-GCM KV family-key sealing (CRLF-safe), cached RSA PKCS#8 service account, `redirect: "error"`, constant-time Bearer auth, `401` OAuth retry, `UNREGISTERED`-only pruning, rate limiting, and `7 / 7` automated Node tests (`node --test`).
- **Standalone Android Relay Integration:**
  - Keystore-sealed `fcmRelayToken` (`SecureCredentialsStore`), strict cross-host token isolation (`ServerConfig.usesDedicatedFcmRelay` + `DoorApiClient.resolveRelayTarget`), `instanceFollowRedirects = false`, `onNewToken` standalone rotation, bounded `ThreadPoolExecutor` + `PARTIAL_WAKE_LOCK` PRIMARY wake fan-out (`AlertMonitorService`), PIN-encrypted `SDCK1:` 1-paste family onboarding (key + Cloudflare URL + token), and automated PowerShell deploy script (`scripts/deploy_cloudflare_fcm_relay.ps1`).
  - Independent Adversarial Review (`cbcca6b0`) resolved 100% (`5` Critical, `8` Important, `5` Minor).
- **Included Commits since `v3.36.0` (`76296c5`):**
  - `2f07c80`: Android Zero-Knowledge E2EE FCM wake engine (`FcmPrivacyEngine`), Keystore family key manager (`FcmFamilyKeyManager`), non-exported Data-Only `SmartDoorCamMessagingService`, and 4-phone `MultiDeviceRolePolicy`.
  - `3752d79`: Pure-Rust FCM HTTP v1 broadcaster (`rust-app/src/fcm.rs`), `--fcm-relay-only` / `--no-default-features` headless 24/7 mode, authenticated `/api/fcm/*` endpoints, and `FCM_SETUP_GUIDE.md`.
  - `7636fb2`: Isolated `SettingsFcmFamilyCard` (`20/8/12` role selector, `ReAuthGateDialog` PIN key sharing, local E2EE wake self-test, synced `SettingsFcmStatusSkeleton`), permanent `AGENTS.md` §9 rules, and full Final Independent Review hardening (reverse-proxy token isolation, `ACTION_WAKE_IMMEDIATE` SSE abort, active SSE wake dedup, server unregister/role re-sync, URL & Arabic error hygiene).
  - `b110e2d`: Automatic discovery of `firebase-service-account.json` in `rust-app/` and current working directory.


## Release `v3.39.0` (Build 51) — Alarm Reliability, Cloud Backfill, 24/7 Mode B Wake & Vision Accuracy Rescue
- **Root Causes Diagnosed & Resolved (Live Tuya API + Cloudflare KV + Vision Forensics):**
  1. **Zero Missing Doorway Events (`initiative_message` DP 212 + Cloud History Backfill + 24/7 Cloudflare Cron):**
     - Proved the doorbell camera reports BOTH motion (`ipc_motion`) and doorbell presses (`ipc_doorbell` / `ipc_doorbell_to_154`) via `initiative_message` (DP 212).
     - Upgraded `TuyaAlarmSnapshotClient` (`parseTypedTriggerShadow`, `parseReportLogsEntries`, `collapseAndFilterBackfill`, `syncMissedCloudEventsSync`) and `LocalMediaStore.insertBackfilledCloudEvents` to accurately classify DP 212 doorbell vs. motion and automatically recover missed events on launch, manual refresh, WorkManager, and reconnect — with doorbell-safe dedup (generic motion never drops a `doorbell_ring`), post-persistence cursor commit, and orphan snapshot cleanup.
     - Upgraded & deployed Cloudflare Worker (`cloudflare-fcm-relay/src/worker.js`, `7/7` Node tests, Version `cdb64b70`) with live 24/7 Mode B Tuya shadow cron (`tuya_cron_configured: true`, timestamp-tie doorbell priority, `pir_state`, single-pass KV primary count, `key_fingerprint: 3DFCA430`).
     - Upgraded `SmartDoorCamMessagingService` MOTION wake path with foreground Live guard, ±55s local visit dedup, fast-timeout hardware snapshot + Face AI, WakeLock handoff to bounded PRIMARY burst (zero Doze gap), fallback persistence when skipped, Night Watch classification, and `backgroundHeadlessPeopleVehiclesOnly` respect.
     - Fixed foreground `DoorbellCallActivity` launch from `MainActivity` (`FLAG_ACTIVITY_NEW_TASK` + single-launch `DoorbellCallCoordinator.claimCallActivityLaunch` + `doorbellFullScreenEnabled` check) so dismissing a ring never closes `MainActivity`.
  2. **Faster, Cleaner Headless Photos & Zero False Alarms (`VehicleShadowClassifier`, `KnownFaceQualityGate`, `FrameQualityPolicy`, `NativeHeadlessWebRtcClient`):**
     - Filtered upper-canopy hanging tree wind in `VehicleShadowClassifier.analyze` (ground-zone bottom-Y gate on both person & vehicle signatures + foliage-swarm guard + accurate touching-pair component count) eliminating `"رصد 5 أشخاص أمام الباب"` and vehicle-fallback false alarms.
     - Added resolution-normalized (`frameWidth`) `KnownFaceQualityGate` + `isPlausibleUnknownFace` (never inverting a known family member match into a false `"شخص مجهول"` alert) and `90s` known-face cooldown in `OnDeviceVisionEngine`.
     - Split strict `isBlankBlackBitmap` (`isStrictlyBlankOrYuvZero`) from bounded initial-frame `isCorruptInitialVideoFrameBitmap` (first `<= 3` H.264 frames in `NativeHeadlessWebRtcClient`), added 3m keyed `TuyaWebRtcConfig` cache (invalidated on ICE/DTLS `FAILED`), switched initial burst request to low-latency `"sd"` (`280ms` fast initial frame sampling), and added `HeadlessFrameTier.PERSON_SILHOUETTE`.
  3. **Zero Silent E2EE Key Mismatch (`FcmFamilyKeyManager`, `SettingsFcmFamilyCard`, `ApiClient`):**
     - Added remote key fingerprint & `primaryCount`/`tuyaCronConfigured` validation with one-sided missing-key & mismatch alerts, automatic key sync on initial key generation / regeneration / import / role switch / token rotation, and hardened token paste sanitization.
- **Independent Review (`e666c9fb`) & Fresh Final Verification:**
  - Resolved 100% of independent review findings (`5` Critical, `5` Important, `5` Minor).
  - Cloudflare Worker: `7 / 7` Node tests passing, live deployed (`tuya_cron_configured: true`, `key_fingerprint: "3DFCA430"`).
  - Android `subst S:`: `BUILD SUCCESSFUL`, `0` compiler warnings, **`135 / 135` JVM unit tests passing across `15` suites**, `PROTO_LOCK_DIFFS = 0`, `MERGED_AD_ID = 0`, `TRACKED_SECRETS = 0`.
  - Live Android 15 Emulator (`127.0.0.1:16416`): Verified automatic backfill of all missed Dec 10 events (`3:47`, `2:38`, `1:56`, `1:18`, `1:16`, `11:28`, **`11:26 رنين جرس الباب`**, `10:50`), live Cloudflare `/api/fcm/test` `2/2` delivery opening `DoorbellCallActivity` cleanly in foreground (`t360`) and dismissing back to `MainActivity` (`t359`), mandatory Top Bar `"إنهاء الجلسة"` tap, `WebViews = 0`, and `0` app errors.


## Release `v3.39.1` (Build 52) — E2EE Photo Delivery for Motion & Doorbell Alerts + Unified Full Motion Event Card Design
- **Live Tuya Platform & HLS Verification:**
  - Verified on `SmartDoorCam` Tuya Developer Platform project (`p1796498544376ktkvns`): all 10 subscribed services are already authorized (`IoT Video Live Stream`, `Video Cloud Storage`, `Camera Service`, `Device Status Notification`, etc.), while `movement-configs` is not self-serve (requires Tuya support ticket) and camera HLS allocation returns a loading-spinner placeholder stream.
- **Root Causes Resolved:**
  1. **Ephemeral Zero-Knowledge E2EE Photo Relay (`SDCP1:`, 120s auto-expiring TTL):**
     - Added pure-Kotlin `FcmPrivacyEngine.encryptPhotoBlob` / `decryptPhotoBlob` (`AES-256-GCM` with random 12B IV, AAD `"SDCP1:photo:v1:<eventId>"`, JPEG/PNG magic validation, `<= 96 KB` cap).
     - Added authenticated, rate-limited `POST /api/fcm/photo` & `GET /api/fcm/photo` to `cloudflare-fcm-relay/src/worker.js` (`8 / 8` Node tests, deployed live `20811120`, strictly opaque `SDCP1:` ciphertext with `expirationTtl = 120s`, ZERO PII, ZERO Google FCM payload changes).
     - Updated `PRIMARY` (`AlertMonitorService`, `HeadlessBurstCoordinator`, `DoorbellCallCoordinator`) to capture real doorway photos FIRST -> upload encrypted `SDCP1:` blob -> THEN broadcast the standard Zero-Knowledge `SDCM1:` wake (also fixed missing `title = "حركة أمام الباب"` in `HeadlessBurstCoordinator` and added `markCloudTriggerHandledLocally` so muted shadows aren't resurrected as photoless cards).
     - Updated `FAMILY_MEMBER` & `HOME_SERVER_CLIENT` (`SmartDoorCamMessagingService`, `DoorbellCallCoordinator`) to fetch & decrypt the ephemeral `SDCP1:` photo (with 3.2s retry for Mode B `cf_` Cron wakes + Home Server fallback), run local On-Device Face AI, save encrypted photo, and fire rich `BigPictureStyle` photo notifications + full Photo Event Cards — with `0` competing WebRTC sessions!
  2. **Unified Full Event Card Design for Motion Alerts (`EventsEngine.isCompactAlertCard`):**
     - Doorway camera activity events (`motion`, `person_detected`, `vehicle`, `face_known`, `face_unknown`, `suspicious_*`) ALWAYS render using the full Event Card layout (`98.dp × 84.dp` thumbnail frame + title + 1-line description + relative time + delete button), while non-camera system notices (`night_watch_start/end`, `session_flush`, `device_restart`, photo-less manual/door/doorbell notices) stay sleek and compact.
  3. **Zero Duplicate Backfill on 1-Min Cron Delay + Plaintext `v1.0/devices/{id}/logs`:**
     - Preferred `/v1.0/devices/{id}/logs?type=7` (plaintext `[bucket, path, aesKey16]` tuples) in `TuyaAlarmSnapshotClient` and widened backfill/local visit dedup slack from `45s` to `90s` after catching a live `7:36` vs `7:37` 49-second Cron duplicate on the emulator screenshot.
- **Verification:** `8 / 8` Cloudflare Worker Node tests + live `/api/fcm/photo` `200 OK`; Android `subst S:` `BUILD SUCCESSFUL` (`136 / 136` JVM tests, `0` warnings, `PROTO_LOCK_DIFFS = 0`, `MERGED_AD_ID = 0`); Android 15 emulator visual screenshot verification + Safe Standby (`WebViews = 0`, Top Bar `"إنهاء الجلسة"`, `0` logcat errors).


## Release `v3.39.2` (Build 53) — Background Motion Notification Rescue, Quick-Visitor Photo Retention & Default Headless AI Capture
- **Root Causes Diagnosed from User's Real-World Night-IR Doorway Test (`7:36:25 PM`, phone at `15%` battery):**
  1. `SmartDoorCamMessagingService.persistFallbackMotionEventAndNotify` had `suppressGenericDaytimePush = !isNightWatch && inlineJpeg == null && cfg.backgroundHeadlessPeopleVehiclesOnly` which silently swallowed background push notifications whenever a motion wake arrived outside Night Watch (`00:00–05:30`) without a pre-attached photo. **Fixed:** always deliver genuine background motion notifications (`SmartNotificationCenter.dispatchSync`) and add fallback when `FcmWakeMotionBurst` finishes with `0` decoded frames.
  2. `ServerConfig.backgroundHeadlessAiEnabled` defaulted to `false` and `backgroundHeadlessMinBatteryPct` defaulted to `15` (blocking photo bursts on fresh installs and on the user's `15%`-battery phone). **Fixed:** enabled on-demand Headless AI capture by default on `PRIMARY` (still strictly disabled on `FAMILY_MEMBER` / `HOME_SERVER_CLIENT` via `MultiDeviceRolePolicy`) and lowered default battery floor to `10%` across both `AppPrefs.load` and `AppPrefs.loadFastUiOnly`.
  3. `HeadlessBurstPolicy.decideNonFaceNotification` muted quick visitors who stepped past the door and back inside before WebRTC connected 3s later (`!motionDetected && bestJpeg != null`), throwing away the captured photo and sending 0 alerts. **Fixed:** `!motionDetected && hasCameraFrame` now alerts `ALERT_MOTION` WITH the captured photo + E2EE `SDCP1:` family relay photo, while continuous daytime swaying tree shadows (`motionDetected = true`, no person/vehicle) remain cleanly muted (`SILENT_LOG_ONLY`).
  4. `AlertMonitorService.dispatchMotionTrigger` previously dropped background alerts when a burst skipped (`LOW_BATTERY`/`COOLDOWN_ACTIVE`) or decoded `0` frames under `backgroundHeadlessPeopleVehiclesOnly = true`. **Fixed:** always dispatches background motion alert + `SDCM1:` wake whenever burst skips (except `FOREGROUND_ACTIVE`) or decodes `0` frames, with explicit `title = "حركة أمام الباب"`.
- **Verification:** `subst S:` `BUILD SUCCESSFUL` (`0` warnings, **`137 / 137` JVM tests across `15` suites**, `PROTO_LOCK_DIFFS = 0`, `MERGED_AD_ID = 0`), Android 15 emulator `v3.39.2` installed & verified (`WebViews = 0`, Top Bar `"إنهاء الجلسة"`, `0` logcat errors).


## Release `v3.39.3` (Build 54) — Live Tuya `movement-configs` Activation, 0.5s Hardware Alarm Photos & Automatic Photoless Backfill Enrichment
- **Tuya Cloud API Authorization Resolved (Ticket `T202612110023`):**
  - Tuya Engineering enabled `GET /v1.0/devices/{device_id}/movement-configs` (`Beta APIs`) on project `SmartDoorCam` (`p1796498544376ktkvns`). Live probe proved **8 / 8** real hardware snapshots download & AES-CBC decrypt cleanly into valid JPEGs in `460–521 ms` (~30 KB each).
- **Production Upgrades & Edge-Case Fixes:**
  1. **Zero-Delay Capability Cache Upgrade (`TuyaAlarmSnapshotClient.kt`):** Bumped `cap_cache_version = 2` so upgrading phones immediately wipe any pre-authorization `28841106` negative cache entry on first launch, and shortened `movement_configs` negative TTL (`24h -> 2h`).
  2. **Pure Alarm Log Query & In-Place Photoless Card Enrichment (`TuyaAlarmSnapshotClient.kt`, `LocalMediaStore.kt`, `MainActivity.kt`):** Queries `/v1.0/devices/{id}/logs?codes=initiative_message,doorbell_pic&type=7` (30 pure alarm entries with plaintext `[bucket, path, aesKey, expireTs]` tuples), widens lookback to `24h`, and pairs recent photoless `motion`/`doorbell_ring` cards 1-to-1 via `matchPhotolessEventsToCloudLogs` + atomic `LocalMediaStore.enrichPhotolessEventAtomic` + On-Device Face AI (including Night-IR CLAHE).
  3. **120s Cron-Safe Freshness Window, Targeted Log Fallback & Multi-Role Parity (`SmartDoorCamMessagingService.kt`, `DoorbellCallCoordinator.kt`, `AlertMonitorService.kt`):**
     - Added `SHADOW_CRON_MAX_AGE_MS = 120_000L` and Tier 3b `fetchAlarmPayloadFromLogsSync` so 1-minute Cloudflare Cron wakes never reject exact hardware photos.
     - `AlertMonitorService.handleInstantMotionSnapshot` now always persists, posts BigPicture photo notifications, and broadcasts E2EE `SDCP1:` photos immediately whenever an exact-moment hardware snapshot arrives (eliminating silent 4G/5G/hooded drops and redundant WebRTC follow-up bursts).
     - `SmartDoorCamMessagingService` uploads E2EE `SDCP1:` photos from `PRIMARY` on Tier A success; `DoorbellCallCoordinator` allows `FAMILY_MEMBER` phones with local Tuya creds to pull exact-moment doorbell photos over pure HTTPS (`0` WebRTC collisions) with automatic relay fallback.
- **Verification:** `subst S:` `BUILD SUCCESSFUL` (`0` warnings, **`139 / 139` JVM tests across `15` suites**, `PROTO_LOCK_DIFFS = 0`, `MERGED_AD_ID = 0`); live Android 15 emulator decrypted **8 / 8** snapshots in `274–698 ms`, automatically recognizing known faces in Night-IR and upgrading photoless cards in-place (`WebViews = 0`, `LOGCAT_FATAL_LINES = 0`, Top Bar «إنهاء الجلسة» tapped).


## Release `v3.39.4` (Build 55) — iPhone-Style Taptic Haptics, Universal Notification Photo Attachment & Auto-Hiding Transient Service Banner
- **Distinct iPhone-Inspired Taptic Haptics (`HapticVibrationEngine.kt`, `SmartNotificationCenter.kt`, `DoorbellCallCoordinator.kt`, `ApiClient.kt`, `SubPages.kt`):**
  - Added pure-Kotlin `HapticSignaturePolicy` + API 26–36 `HapticVibrationEngine` with mutually distinct, amplitude-sculpted micro-pulse waveforms for every doorway event (`MOTION` crisp double-tap, `FACE_KNOWN` ascending 3-tap chime, `FACE_UNKNOWN`/`person_detected` firm double-heartbeat, `CRITICAL_SECURITY` escalating triad, `DOORBELL_CALL` repeating iPhone-style rhythmic cadence with 50s failsafe & instant stop on mute/volume-key/answer/decline/dismiss/timeout, and `ACTIVITY_SUBTLE` precision double tick).
  - Upgraded notification channel IDs (`sdc_ch_critical_v3`, `sdc_ch_people_v4`, `sdc_ch_activity_v3`, `sdc_ch_doorbell_call_v2`), migrated/deleted legacy channels cleanly, attached native API 35+ `setVibrationEffect(...)`, respected OS channel toggles, silent mode & DND, and added Settings toggle (`notifyDistinctHaptics`, default ON).
- **Universal Alert Photo Attachment Audit (`SmartNotificationCenter.kt`, `SmartDoorCamMessagingService.kt`, `OnDeviceVisionEngine.kt`):**
  - Enabled `allowDarkEvidencePhoto = true` on `suspicious_night`, added Tier 7 recent encrypted disk snapshot fallback (`<= 90s`) for doorway alerts after Doze/restart, added `BigPictureStyle` on non-`CallStyle` doorbell fallback, and attached real doorway photos (`TuyaAlarmSnapshotClient` -> E2EE `SDCP1:` relay -> recent snapshot) on `FcmWakeEventKind.ALERT`, `FcmWakeEventKind.DOOR`, and `suspicious_general`.
- **Auto-Hiding Transient Background Service Banner (`AlertMonitorService.kt`):**
  - Eliminated the permanently pinned `"مراقبة كاميرا الباب نشطة"` (`FG_ID = 1001`) notification while staying 100% Android 8–16 crash-free: `onStartCommand` calls `ServiceCompat.startForeground` cleanly then auto-removes the banner after `5s` via generation-guarded `ServiceCompat.stopForeground(STOP_FOREGROUND_REMOVE)` + `nm.cancel(FG_ID)`, avoids repeated re-promotion in `ensureRunning` when already active, and makes `updateServiceBanner` transient/auto-expiring (`5s`) — while keeping `AlertMonitorService`, Pulsar, AlarmManager, WorkManager, FCM, AND all photo motion/security notifications intact in the shade!
- **Verification:** `subst S:` `BUILD SUCCESSFUL` (`0` warnings, **`143 / 143` JVM tests across `16` suites**, `PROTO_LOCK_DIFFS = 0`, `MERGED_AD_ID = 0`); live Android 15 emulator verified `0` pinned `id=1001` notifications after 5s while `AlertMonitorService` remained active, verified native `Composed` multi-amplitude channels, verified `BigPictureStyle` (`640×360` real photo, `AUTO_CANCEL`, no timeout) in notification shade screenshot, `WebViews = 0`, `LOGCAT_FATAL = 0`, Top Bar «إنهاء الجلسة» tapped.



## Release `v3.39.5` (Build 56) — Zero-Knowledge E2EE Cloud Face Sync (`SDCFS1:`) + ~15–25 KB Portraits + Dedicated Cloud Sync Tab
- **True Zero-Knowledge Local-Passphrase Cryptography (`CloudFaceSyncEngine.kt`, `SecureCredentialsStore.kt`):**
  - Implemented `SDCFS1:` two-factor local key derivation: `PBKDF2-HMAC-SHA256` (`210,000` iters) + RFC 5869 `HKDF-SHA256` combining a never-uploaded local Family Sync Passphrase (sealed in Android Keystore) + the 32-byte Keystore Family Key, sealing GZIP-compressed face embeddings + compressed ~15–25 KB thumbnails (`<= 28 KB`, max 240px) + deletion tombstones inside AES-256-GCM with AAD bound to protocol version & key mode + bounded 16 MB inflate guard.
  - Because the local Sync Passphrase NEVER leaves family devices, even full admin access to the Cloudflare Worker + KV + FCM cannot decrypt a single byte.
- **Cloudflare Worker Durable Ciphertext Vault (`cloudflare-fcm-relay/src/worker.js`, `test/worker.test.mjs`):**
  - Added strict Bearer-authenticated `/api/fcm/faces` (`POST` opaque `SDCFS1:` only with PII/plaintext rejection, `GET ?meta=1` 140B check, `GET ?if_none_match=<sha256>` delta unchanged skip, `DELETE` cloud vault wipe) and allowed `< 200 B` `SDCM1: sync_faces` wake events (`9 / 9` worker tests passing, deployed live as Version `d20a8b75-40ab-49ee-8123-f8bc02c24143`).
- **Automatic & Manual Sync Orchestration (`FaceSyncManager.kt`, `DoorRepository.kt`, `SmartDoorCamMessagingService.kt`, `MainActivity.kt`, `ApiClient.kt`):**
  - Unified all 11 face mutation points (`enroll`, `rename`, `role edit`, `delete`, `angle add`, `batch import`, `merge`, `attribution fix`, `sample delete`, `suggestion approve`) through `FaceSyncManager.notifyFacesMutated(...)`, triggering a 2.5s debounced encrypted push + `SDCM1: sync_faces` FCM wake on `PRIMARY` when Automatic Sync is enabled.
  - Family devices pull & merge new faces, portraits, edits, and deletion tombstones silently on `SDCM1: sync_faces` wake (1–2s) and on launch delta check (`0 KB` download when SHA-256 unchanged).
- **Dedicated «مزامنة سحابية» Tab Inside «نقل ومزامنة الوجوه» (`SubPages.kt`):**
  - Extracted self-contained `FacesTransferAndSyncDialog` (0 parent `FacesPage` recompositions) with concentric 3-tab switcher (`مزامنة سحابية` | `تصدير` | `استيراد`), displaying `PRIMARY`-only Automatic (`تلقائية: عند كل إضافة أو تعديل`) vs Manual (`يدوية: عند الضغط يدوياً فقط`) mode toggles, local passphrase management with 6-hex check fingerprint, manual push/pull buttons, and optional cloud vault wipe.
- **Verification:** Cloudflare Worker `9 / 9` tests + live deploy smoke test (`GET /api/fcm/status` + `/api/fcm/faces?meta=1`); Android `subst S:` `BUILD SUCCESSFUL` (`0` warnings, **`149 / 149` JVM tests across `17` suites** including `CloudFaceSyncEngineTest.kt`, `PROTO_LOCK_DIFFS = 0`, `MERGED_AD_ID = 0`); live Android 15 emulator verified Light & Dark themes for both Family & Primary (`تلقائية`/`يدوية`) views (`WebViews = 0`, `LOGCAT_FATAL_COUNT = 0`, Top Bar «إنهاء الجلسة» tapped).



## Release `v3.39.6` (Build 57) — Person Profile Avatar Editing, Doorbell CallStyle Mute Button Contrast Fix & Redesigned 2-Second Hold-to-Fill Home Widget
- **Person Profile Avatar Editing (`LocalMediaStore.kt`, `DoorRepository.kt`, `PersonProfileScreen.kt`, `SubPages.kt`):**
  - Added versioned encrypted avatar replacement (`LocalMediaStore.updateFaceAvatar`) + smart face-centered square portrait crop (`DoorRepository.computeSmartSquarePortraitCrop`, falling back cleanly to centered square if no frontal face detected so any chosen photo always succeeds without modifying recognition embeddings), refreshing avatars instantly across Faces, Person Profile, Events, Recordings, and triggering `FaceSyncManager.notifyFacesMutated` for automatic Zero-Knowledge Cloud Face Sync.
  - Added reusable `FaceAvatarEditDialog` (`SmartActionDialog`) with gallery photo picker + horizontal strip of the person's existing captured training samples (`اختيار من المعرض` / `أو اختر من صور الشخص المحفوظة`), reachable via crisp camera badges on every face card & inside «تعديل بيانات الوجه» in `FacesPage`, and on the 84dp HD avatar & «تعديل بيانات الشخص» in `PersonProfileScreen`.
- **Doorbell CallStyle «كتم» Button White-on-White Fix (`DoorbellCallEngine.kt`, `SmartNotificationCenter.kt`):**
  - Root-caused Samsung One UI (and light-pill OEM skins) rendering the 3rd custom `CallStyle` action on a solid white `#FFFFFF` pill while inheriting white button text.
  - Added `DoorbellCallEngine.resolveCallStyleMuteActionTextColor(manufacturer, isNightMode)` and styled the `CallStyle` `"كتم"` / `"صوت"` action via `SpannableString` (`ForegroundColorSpan` + `StyleSpan(Typeface.BOLD)`) + tinted `IconCompat` (`#111827` deep charcoal on Samsung/light-pill OEMs & Light mode -> 17.7:1 contrast; `#F8FAFC` on stock AOSP Dark mode).
- **Redesigned Home Screen Widget + 2-Second Wall-Clock Hold-to-Fill Confirmation (`DoorOpenWidget.kt`, `DoorWidgetHoldActivity.kt`, `DoorActionReceiver.kt`, `SecurityPolicies.kt`, `AndroidManifest.xml`, `widget_door_open.xml`):**
  - Redesigned Home Screen Widget with adaptive Light/Dark palettes (`drawable-night/` + `values-night/`), vector lock icon (`0` emojis), live `previewLayout`, and automatic rebinding via `DoorOpenWidget.updateAllWidgets` in `MainActivity` & `BootReceiver`.
  - Built strictly non-exported translucent floating `DoorWidgetHoldActivity` (`WebViews = 0`, Keyguard & AppLock protected) featuring a VSYNC wall-clock (`SystemClock.elapsedRealtime()`) **2.0-second hold-to-fill** button (immune to OS animation-scale 0x/0.5x bypasses!) working seamlessly on **both Wi-Fi and 4G/5G**.
  - Pure `WidgetHoldPolicy` adapts fill sweep direction strictly to OS system language (**Right -> Left** in RTL system languages, **Left -> Right** in LTR system languages) while keeping all button labels cleanly in Arabic (`0` Compose recompositions/frame in `Modifier.drawBehind`).
- **Verification:** `subst S:` `BUILD SUCCESSFUL` (`0` warnings, **`155 / 155` JVM tests across `18` suites** including `AvatarMuteAndWidgetHoldTest.kt`, `PROTO_LOCK_DIFFS = 0`, `MERGED_AD_ID = 0`); live Android 15 emulator visually verified Faces & Person Profile avatar editing, CallStyle `"كتم"` button contrast, real pinned Home Widget tap -> `DoorWidgetHoldActivity` live `1.4ث` mid-sweep animation & early-release snap-back (`WebViews = 0`, Top Bar «إنهاء الجلسة» tapped).



## Release `v3.40.5` (Build 63) — Tuya Quota Exhaustion Rescue, Alert/Photo Isolation & Room Camera Stabilization
- **Live Root Causes Confirmed (Tuya OpenAPI + Cloudflare GraphQL + KV):**
  1. **Door Camera & Alerts Outage (`code: 28841004` — `IoT Core trial quota is exhausted.`):**
     - Project `SmartDoorCam` (`p1796498544376ktkvns`, created `2026-12-05`) exhausted its `26,000` calls/month IoT Core Trial quota at `2026-12-13 19:04:34 +01:00` (last `tuya_cron_watermark_v1`). Every IoT Core REST endpoint returned `28841004` while `/v1.0/token`, `/v1.0/open-hub/access/config`, and Pulsar WSS (`mqe.tuyaeu.com:8285`, HTTP `101`) remained reachable.
     - Identified primary burn sources (`~8,600 calls/day` combined): `SubPages.kt` forced `cloudPollSeconds = 15` (`5,760/day`) when enabling Background Headless AI while `TuyaPulsarProtocol.effectiveFallbackPollSeconds` ignored `CONNECTED` Pulsar; Cloudflare Worker cron `* * * * *` (`1,440` shadow + `~650` cold-start token subrequests/day); `MonitorWatchdogWorker` (15m) on both `PRIMARY` & `FAMILY_MEMBER` plus `AlertMonitorService` (20m) issuing 3 sequential log calls whenever empty (`~792/day`); 90–120s foreground health polls; duplicate `webrtc-configs` fetches per live open; zero `28841004` circuit breaker; and `TuyaCloudClient.getDeviceSummarySync` swallowing `success=false` to report `ok=true, deviceOnline=false`.
  2. **Cloudflare KV Quota & Room/Door Alert Cross-Contamination:**
     - Live GraphQL showed `1,197` KV writes + `219` `scriptThrewException` errors on `2026-12-12` and `404` KV writes in `~2.5h` on `2026-12-15` from `202` `cam_room_*` alert photos (`2` KV writes each) + `220` `kv.list` calls.
     - `POST /api/fcm/photo` overwrote the shared `fcm_photo_latest_v1` key with `cam_*` room photos; `SmartNotificationCenter.resolveNotificationBitmap` lacked door/room isolation; and `SmartDoorCamMessagingService` sent `CAM_ALERT` as `kind = "suspicious_night"` which ignored `payload.title` and rendered `"نشاط ليلي مشبوه أمام الباب"`.
  3. **Room Camera (`CameraNode`) Reliability & Presence Bugs:**
     - `CamNodeHub` persisted `status` every `300s` (equal to `CAM_STATUS_TTL_SEC = 300s`) without `blockConcurrencyWhile`, causing false `online: false` on DO eviction, and did not persist the `seq=0` offer blob with `pending`.
     - `Xiaomi Redmi 8A Dual` was still registered as `role=family_member` (`2026-12-12 14:30:57`). Fixed automatic FCM re-sync + cross-service teardown on role switch, `CameraNodeAlertPolicy` thread safety & cooldowns (`60s`/`30s`), `CameraNodeService` cached battery IPC, split `streamExecutor`/`alertExecutor`, Android 14+ FGS fallback, Camera2 auto-reopen, `AudioRecord` error backoff, `10s` idle poll once FCM-synced, `CameraNodeWebRtcPublisher` 6s `DISCONNECTED` grace & stopping connected HTTP polling after 20s, `CameraNodeWebRtcViewer` stale-viewer `close()` guard, and lifecycle-gated `RoomCameraViewerCard` status polling.
- **Fixes & Deployments:**
  - **Cloudflare Worker (`c6632670-62b7-42b8-928d-7e9405b7cb37`):** Cron relaxed `*/10 * * * *`, 60-min `28841004`/`28841002`/`28841006` backoff persisted in `CamNodeHub` (`0` KV writes) and surfaced on `/api/fcm/status`, RAM-only ephemeral `SDCP1:` photo relay in `CamNodeHub` (`0` KV/SQLite writes) with strict door vs `cam_*` latest isolation, 60s `loadDevices` isolate cache, optional `target_role` routing (`viewers` / `camera_node` with rollout fallback), `blockConcurrencyWhile` + `90s` status persist + `seq=0` offer persistence, top-level 503 catch, and updated `scripts/deploy_cloudflare_fcm_relay.ps1`.
  - **Android `v3.40.5` (Build 63):** One-time `cloud_poll_v3405_migrated` resetting legacy `1..179s` poll to `0`; decoupled Background AI toggle from `cloudPollSeconds` (`0/180/300/600s`); `effectiveFallbackPollSeconds` returns `0` when Pulsar `CONNECTED` and `300s` when `RECONNECTING`; `PRIMARY` Pulsar FGS kept promoted on silent `IMPORTANCE_MIN` channel; 1-call empty backfill + `PRIMARY`-only 60m watchdog backfill; `TuyaCloudClient` quota circuit breaker (15m, cleared on force-refresh/token invalidation), explicit Arabic quota error, and 3m `webrtc-configs` cache; 5m/10m foreground health poll (skipped on `CAMERA_NODE` & while viewing room camera); dedicated `room_*` notification specs & photo isolation; full `CameraNode` hardening.
- **Verification:**
  - Cloudflare Worker: **`12 / 12` Node tests passing**, live deployed (`c6632670-62b7-42b8-928d-7e9405b7cb37`), verified live post-cron `/api/fcm/status` automatically latched `tuya_quota_exhausted: true, tuya_last_error_code: 28841004`.
  - Android `subst S:`: `BUILD SUCCESSFUL`, **`161 / 161` JVM unit tests passing across `19` suites**, `FCM_CONFIGURED = true`, `MERGED_AD_ID = 0`, `TuyaWebRtcMqttManager.kt` / `LocalTuyaBridgeServer.kt` / `mobile_player.html` / `webrtc_mqtt.rs` = `0` diffs, `0` real secrets tracked.



## Release `v3.40.6` (Build 64) — Tuya Monthly Quota Economy Plan, Immediate Doorbell Call Dismissal on Door Open & Professional Missed Doorbell Rings Log
- **Monthly Tuya Quota Economy Architecture (`TuyaQuotaEconomyPolicy.kt`, `TuyaCloudClient.kt`, `DataBudgetPolicy.kt`, `DoorRepository.kt`, `AlertMonitorService.kt`, `BackgroundSurvivalWorker.kt`, `SmartDoorCamMessagingService.kt`, `MainActivity.kt`, `SubPages.kt`, `cloudflare-fcm-relay/src/worker.js`, `rust-app/src/state.rs`):**
  - Eliminated all remaining background Tuya API quota leaks across Android, Cloudflare Worker, and Rust/Windows — cutting projected monthly 3-phone consumption to `~1,800–3,600 calls/month` (`~7–14%` of the 26,000 monthly allowance):
    1. Added `POST /api/fcm/primary-heartbeat` + DO `primaryPulsarSeenAtMs` (35m freshness window, sent every 20m by `PRIMARY` Pulsar): skips Worker Tuya shadow cron completely (**0 calls/day**) while `PRIMARY` Pulsar is online, relaxed fallback cron `*/10 -> */15`, and added RAM-only Tuya token cache in `CamNodeHub` (never written to disk/KV).
    2. Removed unconditional 2h idle OAuth pre-warm loop in `AlertMonitorService` and 5400s idle token refresher + forced 30s `relay_only` polling (`86,400/mo`) in `rust-app/src/state.rs`.
    3. Switched cloud log backfill (`AlertMonitorService`, `MonitorWatchdogWorker`, `MainActivity`) to genuine offline-reconnect only (`>= 45s` via `NetworkStateMonitor.addReconnectListener`) or 3h fallback when Pulsar is disconnected.
    4. Prioritized zero-Tuya-cost E2EE `SDCP1:` relay photo fetch FIRST on `FAMILY_MEMBER` phones before direct Tuya `movement-configs` HTTPS (`shouldPreferFreeRelayPhotoFirst`).
    5. Extended `webrtc-configs` & direct `healthCache` TTLs to `5m`, foreground health poll to `10m/15m`, reused Pulsar online state in `SAVER`/`STRICT_RESERVE`, and replaced post-door-open `refreshAll()` with `refreshLocalOnly(force = true)` (0 Tuya calls).
    6. Added persisted local `TuyaQuotaTracker` (`sdc_tuya_quota_v1`) + 3-tier automatic economy policy (`NORMAL` / `SAVER` / `STRICT_RESERVE`) reserving quota strictly for Doorbell, Live Stream, and Door Open, surfaced via an isolated leaf `QuotaEconomyStatusCard()` inside Settings -> Cloud.
- **Immediate Doorbell Call Dismissal on Door Open (`DoorbellCallEngine.kt`, `DoorbellCallCoordinator.kt`, `DoorbellCallActivity.kt`, `DoorRepository.kt`, `FcmFamilyKeyManager.kt`, `SmartDoorCamMessagingService.kt`, `MainActivity.kt`):**
  - Added `DoorbellCallEngine.endByDoorOpened` & `DoorbellCallCoordinator.dismissActiveCallOnDoorOpened`: opening the door from ANY entry point (call screen Hold-to-Open pill, notification action, Live button / confirmation / re-auth dialog, Home widget/tile, or another family phone via zero-knowledge `FcmWakeEventKind.DOOR` broadcast) immediately stops ringing/vibration, cancels the `CallStyle` notification, finishes `DoorbellCallActivity`, upgrades the single doorbell event in-place (`"تم فتح الباب للزائر"`), and terminates answered doorbell live sessions (`doorbellAnsweredSession == true`) cleanly into Safe Standby.
- **Zero Delayed Offline Ring Replays + Professional Missed Doorbell Rings Log (`DoorbellCallEngine.kt`, `DoorbellCallCoordinator.kt`, `AlertMonitorService.kt`, `TuyaAlarmSnapshotClient.kt`, `LocalMediaStore.kt`, `SmartNotificationCenter.kt`, `FcmPrivacyEngine.kt`, `EventsEngine.kt`, `HeaderAndFilterState.kt`, `SecurityPolicies.kt`, `AppIcons.kt`, `SmartEventAndNightVisionPolicy.kt`, `SubPages.kt`, `cloudflare-fcm-relay/src/worker.js`):**
  - Enforced a strict `45s` live freshness boundary (`LIVE_RING_MAX_AGE_MS`, `55s` Worker cron) across Pulsar backlog, Cloud Poll, Worker Cron (`ev: "missed_ring"`, `id: "cf_mr_<origTsMs>"`), and delayed FCM wakes so offline/delayed rings NEVER trigger live full-screen incoming calls.
  - Added `doorbell_missed` event lifecycle with `±75s` chronological deduplication, in-place unanswered-timeout upgrade (zero duplicate cards), true original press timestamp, visitor photo & Face AI identity chip, calm non-ringing `CATEGORY_MISSED_CALL` notifications (single + offline catch-up summary deep-linking directly into `"missed"`), dedicated `"فائتة"` filter chip, Today missed-rings strip, header subtitle count, and vector `AppIcons.PhoneMissed`.
- **Verification:**
  - Cloudflare Worker: **`13 / 13` Node tests passing** (note: local Wrangler CLI is currently logged into a different Cloudflare account than `smartdoorcam-fcm-relay`; Android `v3.40.6` is 100% backward-compatible with live Worker until deployed on the relay account).
  - Rust (`rust-app`): `cargo check` passed (`CARGO_EXIT = 0`).
  - Android `subst S:`: `BUILD SUCCESSFUL`, **`172 / 172` JVM unit tests passing across `20` suites** (including new `TuyaQuotaEconomyAndMissedRingTest.kt`), `VERSION_CODE = 64`, `VERSION_NAME = 3.40.6`, `FCM_CONFIGURED = true`, `MERGED_AD_ID = 0`, Protocol Scope Lock = `0` diffs, `0` real secrets tracked.
