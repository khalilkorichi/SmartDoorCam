# SmartDoorCam Project Standards & Architecture Rules (Android + Windows)

These rules apply permanently across the entire repository (`android-app/` and `rust-app/`) for ALL existing and future screens, buttons, modals, dialogs, cards, and UI designs.

## 1. Mandatory Global RTL Skeleton Screen & Shimmer Standard
- **Strict Right-to-Left (RTL) Shimmer Direction:** Every loading skeleton and busy-action shimmer sweep MUST animate smoothly from **Right to Left (RTL)** to match Arabic visual flow. Never use LTR shimmer sweeps.
- **Zero Spinners for Content Loading:** Never introduce raw `CircularProgressIndicator`, blank empty screens, or generic `"جاري التحميل..."` / `"لا توجد بيانات"` flashes during initial data hydration or manual refresh. Always mirror the exact final layout geometry (1:1 dimensions, aspect ratios, radii, and spacing) to guarantee **zero layout shift**.
  - *Exception:* Keep determinate progress bars (storage usage, 25s camera reboot countdown) and explicit 4-stage live connection step indicators (`LiveConnectionStageStrip`).
- **Mandatory Coverage for All Future UI:**
  - **New Screens / Pages / Lists / Grids:** Must provide a matching Skeleton component using `SkeletonSystem.kt` (`SkeletonBox`, `SkeletonCircle`, `SkeletonTextLine`, `SkeletonPill`, `SkeletonContainer`, `SkeletonTransition`) on Android and `.sdc-skel` / `.sdc-skel-*` on Windows (`rust-app/ui/index.html`).
  - **New Buttons & Async Actions:** Every button that triggers an async operation (network, disk, encryption, door/camera commands, save/delete/export) MUST apply `Modifier.rtlButtonShimmer(busy)` (Android) or `.sdc-skel-btn-busy` (Windows) while busy, keeping the button stable and readable.
  - **New Dialogs / Modals / Popups:** Must lock native RTL from Frame 0 (`LocalLayoutDirection provides LayoutDirection.Rtl` + `View.LAYOUT_DIRECTION_RTL`) and render matching RTL skeletons while data/media prepares, plus `rtlButtonShimmer` on busy confirm buttons.
  - **New Media / Thumbnails / Avatars:** Must display an RTL shimmer placeholder (`darkStage = true` on dark media surfaces) until decoded; never flash blank dark boxes or overlapping icons.
- **Stale-While-Revalidate Policy:** Initial load uses skeletons; background polling refreshes (`refreshLocalOnly`, 60s health checks) must NEVER re-show full-page skeletons while valid data is already visible.
- **Performance & Accessibility:**
  - Android: Always drive shimmer from the single lazy `ShimmerClockHost` (`LocalShimmerClock`) and draw exclusively inside `drawBehind` (0 recompositions/frame, 0% CPU when `activeSkeletonCount == 0`, `shadowElevation = 0.dp` on skeleton cards).
  - Respect system Reduced Motion (`Settings.Global.ANIMATOR_DURATION_SCALE == 0f` on Android; `@media (prefers-reduced-motion: reduce)` on Windows) by falling back to a calm static surface.
  - Accessibility: Hide decorative skeleton blocks (`clearAndSetSemantics {}` / `aria-hidden="true"`) and place one Arabic polite status announcement on the skeleton container (`LiveRegionMode.Polite` / `aria-live="polite"`).

## 2. Smooth App Entry & Zero-Overlap Standby
- Never stack loading placeholders on top of standby/action overlays (e.g., camera standby icon/button must be mutually exclusive with `!runtimeReady` skeleton and unconfigured setup state).
- During initial health check (`health == null && !initialHealthLoaded`), show neutral calm skeleton indicators rather than alarming red error states.

## 3. Core Platform & Protocol Guardrails
- Never alter Tuya WebRTC / MQTT signaling protocol logic (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `rust-app/src/webrtc_mqtt.rs`) during UI/UX work.
- Zero emojis and zero unnecessary technical jargon in user-facing Arabic UI (use custom vector `AppIcons` / inline SVG icons).
- Maintain automatic theme parity across Light (`WindowsLightPalette` / `:root`) and Dark (`ObsidianDarkPalette` / `html.dark`) modes on both Android and Windows.

## 4. Mandatory Dialog Button Spacing, Logical Motion & Concentric Dock Geometry
- **Zero Touching Dialog Buttons (Always Use `SmartActionDialog`):** Never pass `Button` + `OutlinedButton` directly into raw Material 3 `AlertDialog` `confirmButton`/`dismissButton` slots (which causes borders to touch with `0.dp` gap in RTL). Every confirmation, delete, rename, and info dialog MUST use `SmartActionDialog` (in `AppDialogs.kt`), enforcing:
  - Native Frame-0 RTL (`View.LAYOUT_DIRECTION_RTL` + `LocalLayoutDirection provides LayoutDirection.Rtl`).
  - Explicit `horizontalArrangement = Arrangement.spacedBy(12.dp)` between action buttons, equal `44.dp` height, `Modifier.weight(1f)` symmetry, and `.rtlButtonShimmer(busy)` support.
- **Logical Edge-Anchored Enter/Exit Animations:** Any floating panel or prompt anchored near the bottom edge (above `FloatingNavDock`, such as `SessionExitFloatingBox` or `CameraRebootFloatingBox`) MUST enter by sliding **up from the bottom (`+Y -> 0`)** and exit by sliding **down to the bottom (`0 -> +Y`)**. When anchored below a top dock (`navOnTop == true`), mirror symmetrically (`-Y -> 0` enter, `0 -> -Y` exit). Never invert enter vs. exit direction.
- **Concentric Corner Radii & Uniform Inset Padding on Floating Docks/Pills:** Whenever an active rounded pill sits inside a rounded container (`FloatingNavDock`, segmented tab bars, floating cards), ALWAYS enforce:
  - Generous uniform inset padding `P >= 8.dp` on outer edges (`FloatingNavDock`: `outerRadius = 26.dp`, `inset = 8.dp`, `innerRadius = 18.dp`, satisfying `R_inner = R_outer - P`) so the active pill NEVER touches or pinches against the container border.
  - Clear breathing room between any drag handle pill and the active tab pill.

## 5. Mandatory 100% Standalone Independence from Tuya / Smart Life Mobile Apps
- **Zero Dependency on Official Tuya / Smart Life Apps:** SmartDoorCam is designed to completely replace the official Tuya / Smart Life Android apps so the user can uninstall them permanently once development is complete.
- **Strictly Forbidden Patterns:** NEVER depend on, bridge, scrape, or intercept notifications or intents from `com.tuya.smart`, `com.tuya.smartlife`, or any third-party companion app (never add `NotificationListenerService` bridges tied to Tuya app notifications).
- **Required Standalone Architecture:** All live streaming, motion/doorbell background triggers, screen-off wakeups, face recognition, recording, and door control MUST operate 100% independently using only direct Tuya Cloud OpenAPI credentials, native WebRTC/MQTT signaling, and native Android OS primitives (`AlertMonitorService`, `AlarmManager` with `SCHEDULE_EXACT_ALARM`, `WorkManager`, and on-device ONNX AI).

## 6. Mandatory Performance, Zero-Jank UI, Data-Efficiency & Smart Event Hygiene Rules
These permanent rules were extracted from real root causes proven & resolved across live Android 15 profiling and production diagnostics (`PERF_DATA_AUDIT.md`) and MUST be enforced on every future screen, dialog, network call, cache, media player, event store, or ONNX vision change:

### 6.1 Zero-Jank Tab Switching & Compose Scope Hygiene
- **Constant Header Height & Zero Layout-Resize Loops:** Top contextual headers (`TopAppHeaderCard`) MUST maintain identical fixed row height across all tabs (`50.dp` Row 1 for unclipped Arabic typography + `AnimatedContent(...).using(null)`). NEVER trigger `SizeTransform` or `onSizeChanged -> MutableState` backwards-write loops on containers above `HorizontalPager`.
- **Narrow State Read Isolation & `derivedStateOf` Short-Circuit:** Never read high-frequency or navigation states (`pagerState.currentPage`, `activePage`, `programmaticTargetPage`, `FaceSyncManager.status`, `AppUpdateDownloader.state`, `CameraRebootController.state`, `OnDeviceVisionEngine.overlayState`) directly inside root `SmartDoorCamRoot`. Isolate them in dedicated leaf hosts (`TopHeaderHost`, `FloatingDockHost`, `LiveAiOverlayCanvas`, `CameraRebootOverlayHost`, `LazyKeepAlivePageHost`), `snapshotFlow`, or short-circuited `derivedStateOf` (e.g., `blockLiveSwipeForSessionGuard` reads `isCameraSessionActive && !keepSessionAlive && activePage == AppPage.LIVE` so Safe Standby tab clicks cause **0 root recompositions**).
- **Lazy-Once Keep-Alive Tabs:** Keep `HorizontalPager(beyondViewportPageCount = 4)` wrapped in `LazyKeepAlivePageHost` so cold start composes ONLY `AppPage.LIVE` (`0ms` offscreen overhead) while visited tabs remain warm permanently (zero repeat creation/disposal jank or `LazyListState` loss).
- **Zero-Allocation `ModifierNodeElement` Shimmer & 0% Idle GPU:** Implement shimmer via `ModifierNodeElement` (`RtlShimmerElement` / `RtlButtonShimmerElement`) with idle fast-path (`if (!enabled) return this`), `onPlaced`, and canvas `translate` (zero `Modifier.composed`, zero per-frame `Brush`/`Pair` allocations). NEVER mount `SkeletonBox`/`rtlShimmer` on offscreen `!pageVisible` tabs — render a static calm placeholder so `ShimmerClockHost` ticks at **0% GPU when idle**.
- **Collection & Snapshot Discipline:** Never annotate collection-bearing (`List`/`Map`) snapshots with `@Immutable`; short-circuit selection `associateBy` maps when `selectedIds.isEmpty()`; always build multi-section screens (`SettingsPage`) with keyed `LazyColumn` + `contentType` (never eager `Column(verticalScroll)`). Seed Frame-0 snapshots (`TabViewSnapshotCache` keyed by full O(N) field hash + `LocalMediaStore.dataVersion` + `filterTimeKey`; `PersonProfileScreen` Frame-0 seed + gallery skeleton) to prevent skeleton flashes on tab re-entry.

### 6.2 Instant Dialogs, Menus & Overlay Trays
- **Popup & Dialog Scope Isolation (`DialogOverlayScope`):** Never read mutable dialog, calendar, preview, profile, or `DropdownMenu` open states (`mediaPreviewState`, `selectedProfileFaceIdState`, `filtersExpandedState`, `pendingDelete*State`, `showCalendarDialogState`, menu `expanded`) inside root screens (`SmartDoorCamRoot`), full feeds (`EventsPage`, `RecordingsPage`), or heavy grid cards (`RecordingGridCard`). Always pass state holders or lambda providers (`() -> Boolean`) into non-inline leaf scopes (`DialogOverlayScope`, `RecordingCardOverflowMenu`) so opening any dialog/menu triggers **0 parent page/card recompositions**.
- **Self-Contained Dialog Form State:** Hoist mutable text/draft inputs (`renameInput`, `sharePin`, picker search) inside narrow child dialog composables so keystrokes never recompose the feed behind the dialog.
- **Overlay Filter Trays (Zero Feed Re-Measure):** Render expandable filter panels (`LibraryAdvancedFilterTray`) as GPU-only overlays (`slideInVertically` + `fadeIn`, `shadowElevation = 0.dp`, `.verticalScroll(rememberScrollState())`, non-semantic `detectTapGestures {}` tap-absorber) above a tap-to-dismiss scrim — never `expandVertically` inside a `Column` above a `weight(1f)` list/grid.
- **Lightweight Dialog & Grid Primitives:** Keep `SmartActionDialog` elevation ultra-light (`3.dp` Light / `0.dp` Dark), use `LazyColumn` inside dynamic picker dialogs, use lightweight `Box` cells for 35–42 cell calendars (`ArabicMonthCalendarDialog`), and forbid per-tile live `Modifier.blur(...)` in scrollable grids (`PersonProfileScreen`).

### 6.3 Zero-Waste Data Budget, TLS Reuse & Background Burst Discipline
- **Lifecycle-Gated Polling & Backoff (`DataBudgetPolicy.kt`):** Pause all foreground health/night-watch polling strictly via `repeatOnLifecycle(Lifecycle.State.STARTED)`, relax intervals off `AppPage.LIVE`, never silently override `cloudPollSeconds == 0` into aggressive 15s wakeups, and enforce exponential backoff on Pulsar/SSE/update failures.
- **Metered Cellular Background Burst Budget (`HeadlessBurstPolicy.kt`):** Enforce stricter 4G/5G motion budgets (`CELLULAR_MOTION_COOLDOWN_MS = 120s`, rolling `CELLULAR_HOURLY_MOTION_CAP = 6/hr` excluding Doorbell triggers, tightened `5s` normal / `10s` extended cellular burst windows), record hourly quota only after actual burst launch (not on preempt), and skip redundant daytime 4G/5G follow-up WebRTC bursts once an exact-moment hardware snapshot (`TuyaAlarmSnapshotClient`) has already been saved (while still permitting Wi-Fi & Night-IR follow-up checks).
- **Cached LAN TLS Contexts (`LanTlsTrust.kt`):** Always reuse cached `SSLContext`, `SSLSocketFactory`, and `HostnameVerifier` per host/fingerprint so HTTP/1.1 keep-alive and TLS session resumption stay active (never allocate a fresh `SSLContext` per request).
- **Delta-Gated Sync & Conditional Updates:** Gate automatic LAN Face Sync on SHA-256 payload hash change + 6h cooldown + 30m unreachable backoff; gate silent GitHub update checks on unmetered networks, `ETag`/`If-None-Match` (`304 Not Modified`), and semver comparison **before** fetching `checksums.txt`.
- **Multi-Tier Coalesced Media Caching:** Scope thumbnail RAM + encrypted disk keys by server URL (`DoorRepository.thumbnailCacheKey`), coalesce concurrent fetches via `InFlightCoalescer` (cancelling underlying work only when the last waiter leaves), suppress retry storms via `NegativeResultCache`, gate offscreen `MediaThumbnail` loads on `LocalPageVisible`, and short-circuit local tab switches with `LocalMediaStore.dataVersion` (`0 KB` when unchanged).
- **Bandwidth-First Event & Background Media:** Prefer ready `snapshotUrl` JPEGs over video frame extraction on event rows, persist unsupported cloud-API cooldowns on disk (`TuyaAlarmSnapshotClient`), skip redundant doorbell WebRTC bursts when a fast snapshot already succeeded, and request `"sd"` resolution on headless background AI bursts (escalating only as a hardware wake fallback if no SD frame arrives).

### 6.4 Video Playback, Concurrency & ANR/Memory Hygiene
- **Sparse Disk Caching, 24-Chunk SDCV1 LRU & Refcounted Pinning (`VideoChunkCacheEngine.kt` / `LocalMediaStore.kt`):** Stream remote LAN videos through `SparseDiskVideoCache` (256 KB aligned chunks, 80 MB LRU, 64 MB cap on `200 OK`, 32-stripe locks + `ConcurrentHashMap` refcounted `activeCounts` + `PinnedCompleteFile` across playback/export/share) and local encrypted videos through `EncryptedVideoMediaDataSource` (`24`-chunk / 1.5 MB LRU + reusable buffer so looping 10s clips requires zero repeat AES decrypts) — never buffer unbounded `200 OK` videos in RAM or re-download on loop/scrub/reopen.
- **Zero-Recomposition Native Video Refs & Stale-Player Identity Guards (`SubPages.kt`):** Keep imperatively mutated playback references (`MediaPlayer`, `MediaDataSource`, `Surface`, `TextureView`, `videoPrepJob`, `stageSize`, `contentAspect`, `vidWidthPx`, `vidHeightPx`) in a plain non-Snapshot holder (`MediaPreviewNativeRefs`) rather than `mutableStateOf` so `MediaPreviewDialog` avoids Frame-1 recomposition storms, and guard ALL `MediaPlayer` callbacks (`OnPrepared`, `OnVideoSizeChanged`, `OnInfo`, `OnError`) with `refs.mediaPlayer === mp` so recreated surfaces never process stale callbacks.
- **Zero-Main-Thread Native Media & Service Teardown:** Never run `MediaPlayer.setDataSource`, `stop()`, `release()`, `MediaDataSource.close()`, `HttpURLConnection.disconnect()`, or blocking `HeadlessBurstCoordinator.preemptForForegroundSync` / `OnDeviceVisionEngine.onStreamStopped` on the Main Thread (`AlertMonitorService.onTaskRemoved` / `stopWorkerSafely` MUST run teardown on a background worker thread). On dialog dismiss: clear listeners & cancel prep job synchronously on Main, invoke non-blocking `AbortableMediaDataSource.abortActiveIo()`, `cancelAndJoin` the prep job on IO, then release `MediaPlayer`/`MediaDataSource`/`Surface` exactly once via a single owner. Never run `MediaMetadataRetriever` in parallel with `MediaPlayer` on the same video URL.
- **Zero Main-Thread Startup & IPC Stalls:** Offload cold-start `SharedPreferences`, Keystore/AES, `WorkManager` Room enqueue, `AppUpdateDownloader.hydrateSavedMeta`, and Binder IPC checks (`AlarmManager`, `PowerManager`, `BiometricManager`, `NotificationManager`) to `Dispatchers.IO`, and stagger background ONNX/face-cache warmups past first frame so `ioLock` never blocks cold start.

### 6.5 Smart Event Coalescing & Night-IR Vision Discipline (`onnx-vision-deploy`)
- **Visit-Window In-Place Event Coalescing (`VisitEventCoalescer` in `SmartEventAndNightVisionPolicy.kt`):** Restrict coalescing strictly to visit-lifecycle kinds (`motion`, `person_detected`, `vehicle`, `face_known`, `face_unknown`, `door_open`, `door_close`, `doorbell_ring`, `suspicious*`) — NEVER coalesce or suppress system/scheduled events (`scheduled_photo`, `scheduled_video`, `night_watch_*`, `device_restart`, `session_flush`). Within `<= 30s`, upgrade generic `motion` in-place when a richer identity/person/vehicle/door event arrives, suppress trailing generic `motion`, and coalesce silent shadows over a `10m` window.
- **Atomic Door-Event Snapshot Reuse & Safe Orphan Deletion (`LocalMediaStore.kt`):** Execute active-visit snapshot reuse (`<= 30s`), recognized-person enrichment, and event insertion inside a single atomic `synchronized(ioLock)` call (`pushDoorActionEventAtomic`) to prevent TOCTOU snapshot deletion races and eliminate duplicate door JPEGs. Restrict orphan cleanup strictly to `url.startsWith("/media/snapshots/")` unreferenced by ANY live event (`snapshotUrl` or `videoUrl`), delete outside `ioLock`, and skip `SmartNotificationCenter.dispatch` whenever `PushEventResult.suppressed == true`. Keep silent shadow logging disabled by default (`ServerConfig.saveSilentShadowEvents = false`).
- **Night-IR Scene Enhancement & Face Pipeline Parity (`NightIrVisionPolicy` + `OnDeviceVisionEngine.kt`):** Detect Night-IR frames via `meanLum < 82f || (meanChroma < 3.8f && meanLum < 175f)` (catching monochrome IR with bright foreground walls while excluding neutral overcast daylight). Apply bounded 64-row-strip clipped-CDF CLAHE + adaptive gamma (`0.54f`) enhancement on Night-IR retries, ALWAYS run `FaceAiEngine.alignFace112` and `computeLaplacianSharpness` on the **enhanced bitmap** when retry succeeds (recycling cleanly in `finally`), and check unknown-entry streaks with `>=` (`unknownConsecutiveStreak >= requiredUnknownStreak`) so threshold transitions never drop real intruders.
- **Multi-Blob Pedestrian vs. Vehicle/Shadow Classification (`VehicleShadowClassifier`):** Use adaptive Night-IR diff thresholds (`14/17/22`), reject whole-frame AGC/porch-light jumps (`|globalMeanShift| > 32` or `changed/roi > 0.65`), and run 4-connected-component labeling (CCL) checking upright pedestrians and close-up touching pairs (`aspect <= 1.35`) BEFORE wide horizontal vehicles (`aspect >= 1.36`) while requiring 2 consecutive frames in headless bursts (`ps >= 2`) so walking Night-IR people alert as `person_detected` (`ALERT_PERSON`) without 1-frame AGC false alarms.

## 7. Autonomous Zero-Manual-Step GitHub Push & Release Publishing Standard
- **Git Push (`http.sslBackend = openssl`):** This repo's `.git/config` uses `http.sslBackend = openssl` (full TLS verification honoring `GIT_SSL_CAINFO`). Always push the clean audited public `main` branch (advanced cleanly via `git commit-tree` from `master^{tree}` with `-p main` so pre-Track-3 local `master` commits are never exposed publicly) and annotated tag `vX.Y.Z` directly via `git push origin main vX.Y.Z`.
- **Direct APK Release Upload (`scripts/publish_github_release.py`):** NEVER ask the user to manually run `gh release create` or manually upload APKs! On Windows under HTTPS proxies, Go's `gh.exe` and Schannel `curl.exe` ignore `SSL_CERT_FILE`, whereas `python scripts/publish_github_release.py` uses Python's OpenSSL `ssl.create_default_context()` (100% strict TLS verification + native `HTTPS_PROXY` + `SSL_CERT_FILE` + native UTF-8 Arabic path handling + 256 KiB streaming uploads to `uploads.github.com` using the user's `gh auth token` strictly in-memory).
- **Mandatory End-to-End Release Command:** After building fresh per-ABI APKs (`arm64-v8a`, `armeabi-v7a`, `x86_64`), generating `checksums.txt` + `RELEASE_NOTES_vX.Y.Z.md`, pushing `main` + `vX.Y.Z`, run directly:
  ```powershell
  python scripts/publish_github_release.py --tag vX.Y.Z --title "SmartDoorCam Android vX.Y.Z (Build N)" --notes-file "android-app/app/build/outputs/apk/debug/RELEASE_NOTES_vX.Y.Z.md" --assets-dir "android-app/app/build/outputs/apk/debug" --latest
  ```
  It creates/updates the GitHub Release, streams all 3 APKs + `checksums.txt`, and verifies `/releases/latest` + exact SHA-256 digests before returning `exit 0`. Never commit `.apk` binaries into Git history.

## 8. Mandatory Concise One-Line Arabic UI Copy & Zero-Jargon Standard
These permanent copywriting rules apply to ALL existing and future cards, event logs, settings subtitles, status strips, banners, and dialogs across both Android and Windows:
- **Strict One-Line Concise Descriptions (`<= 45–55` chars, `maxLines = 1` on Event Cards):** Never write multi-sentence explanations, bloated filler, or redundant parenthetical prose inside event cards, settings switch subtitles, or status banners. Every event card description (`EventRowCard`) MUST be a crisp, single-line Arabic phrase (`maxLines = 1, overflow = TextOverflow.Ellipsis`), and every new event producer + `EventsEngine.formatCleanEventDetails` MUST emit clean 1-line summaries (e.g., `"صورة من البث المباشر"`, `"مقطع فيديو محفوظ"`, `"حركة خفيفة بدون إشعار"`, `"تم تحديث الاتصال بالكاميرا"`, `"حركة قرب الباب"`, `"الحماية الليلية (00:00 – 05:30)"`, `"العودة للوضع النهاري"`).
- **Zero Technical Jargon & Internal Implementation Leaks:** Never expose protocol names, internal mechanics, raw hostnames, crypto ciphers, HTTP status codes, or raw byte units (`WebRTC`, `MQTT`, `Pulsar`, `TURN`, `Relay`, `CGNAT`, `ONNX`, `SDCV1`, `AES-256-GCM`, `SHA-256`, `HTTP 403`, `mqe.tuyaeu.com`, `Message Service`, `Tuya IoT Platform`, `4016 KB`, `~1.5 MB`, `0 جلسات خاملة`, `تفريغ جلسات`, `النوابض الفيزيائية`, `Android 12–15`, `بدون كمبيوتر`) in user-facing Arabic text. Use natural everyday Arabic instead (`"تحسين الاتصال"`, `"تحديث اتصال الكاميرا"`, `"ملف موثّق"`, `"مشفّرة برمز الحماية"`, `"فحص سريع عند الجرس أو الحركة"`).
- **Display-Time Condensation for Legacy Persisted Events:** Keep `EventsEngine.formatCleanEventTitle` and `EventsEngine.formatCleanEventDetails` normalizing both new AND older persisted events on disk so users never see legacy verbose/jargon strings after upgrading.

## 9. Mandatory Firebase FCM Zero-Knowledge Privacy, E2EE & Multi-Device Safety Rules
These permanent security, privacy, and multi-device rules govern ALL future push-wake, notification, relay, and multi-phone work across both `android-app/` and `rust-app/`:
- **9.1 Zero-Knowledge Wake-Only FCM (`SDCM1:` AES-256-GCM E2EE, `< 2 KB`, Data-Only):**
  - Strictly FORBID sending visitor names, roles/relationships, face embeddings, images, snapshot URLs, or plaintext FCM `notification` blocks through Google/Firebase servers.
  - Every FCM message MUST be a High-Priority `data`-only wake envelope carrying ONLY `{"sdcm": "SDCM1:<base64(iv12 || ciphertext || tag16)>"}` encrypted with AES-256-GCM (random 12-byte IV, AAD `"SDCM1:wake:v1"`, 128-bit tag) using the shared 32-byte family key sealed in Android Keystore (`SecureCredentialsStore`) and OS-protected relay storage (`dpapi.rs`, `0600` on Unix).
  - Enforce `FcmPrivacyEngine.decryptAndValidateWake` strictly: `< 2048 B` wire size cap, exact lowercase 5-key flat-JSON allowlist (`v`, `ev`, `ts`, `id`, `src`), explicit rejection of PII/URL keys (`name`, `person`, `face`, `image`, `photo`, `snapshot`, `url`, `role`), `90s` anti-replay window, and cross-channel event deduplication (`FcmWakeDedupRegistry`) without letting generic wakes suppress rich LAN SSE events.
- **9.2 Zero Google Telemetry & Zero Cloud Media Storage:**
  - Strictly FORBID adding `firebase-analytics`, `firebase-crashlytics`, `firebase-perf`, `firebase-storage`, `firebase-firestore`, `firebase-database`, or Google Ads/`AD_ID` dependencies to `android-app/` or `rust-app/` (allow ONLY `com.google.firebase:firebase-messaging`).
  - Keep `firebase_analytics_collection_deactivated = true` and `google_analytics_adid_collection_enabled = false` pinned in `AndroidManifest.xml`, keep `SmartDoorCamMessagingService` non-exported (`android:exported="false"`), and verify merged manifests always contain `0` `AD_ID` permissions.
- **9.3 Strict Secret Isolation, Memory Hygiene & Conditional Public Build:**
  - NEVER commit `google-services.json`, `firebase-service-account*.json`, `*firebase-adminsdk*.json`, `fcm_e2ee_key*`, or `fcm_devices.json` into Git (only sanitized `.example` templates with placeholder values are allowed).
  - NEVER embed `firebase-service-account.json` or any FCM HTTP v1 sending credential inside `android-app/` — Android acts strictly as an encrypted FCM receiver; authenticated FCM HTTP v1 broadcasting runs exclusively on the trusted home server / headless relay (`rust-app/src/fcm.rs`) using hardened HTTPS-only, no-redirect clients, RS256 PKCS#8 OAuth2 with 401 cache invalidation, strict `UNREGISTERED`-only token pruning, rate-limited `/api/fcm/*` endpoints, and volatile memory zeroization (`.fill(0)` / `write_volatile`).
  - Keep `com.google.gms.google-services` applied conditionally in `android-app/app/build.gradle.kts` (`BuildConfig.FCM_CONFIGURED`) so builds and JVM tests always succeed cleanly both WITH and WITHOUT `google-services.json`.
  - NEVER log raw FCM tokens, raw E2EE keys, PINs, or decrypted wake payloads via `Log.*`; gate local PIN-protected family key sharing (`SDCK1:`, PBKDF2 600k) behind `ReAuthGateDialog` (when App Lock is enabled) and Android `EXTRA_IS_SENSITIVE` clipboard flags.
- **9.4 Multi-Device Conflict Prevention (`MultiDeviceRolePolicy`):**
  - Prevent Tuya Pulsar `Failover` subscription stealing and camera P2P `close_reason=100` collisions across multi-phone households (up to 4 phones) via explicit device roles:
    - `PRIMARY`: Sole direct-cloud owner of `TuyaPulsarClient` WSS, cloud polling, and headless background WebRTC AI bursts.
    - `FAMILY_MEMBER`: Receives instant encrypted `SDCM1:` FCM wakes and safe notifications without opening competing Pulsar subscriptions, cloud polls, or headless camera bursts.
    - `HOME_SERVER_CLIENT`: Syncs via home-server LAN SSE + encrypted FCM wakes without direct camera contention.
  - Headless relay mode (`--fcm-relay-only` / `SDC_FCM_RELAY_ONLY=1`, `--no-default-features` on Linux/RPi) MUST use quota-safe single-call trigger shadow polling (`30s` default) and keep `rust-app/src/webrtc_mqtt.rs` untouched (`0` diffs).

---

## Curated Agent Skills Directory & Usage Guide (from skills.sh)

> **Source Verification:** Every skill below was inspected directly on `https://www.skills.sh/` (reading each skill's published `SKILL.md` rules, triggers, and workflows) and curated specifically for **SmartDoorCam Android** (`Kotlin` / `Jetpack Compose` / `ONNX Runtime` / `Android WebView` + `Native WebRTC`). Unrelated frameworks (React/Next.js/Vue/Django/iOS-only/Wear OS/CameraX/LiteRT `.tflite`) were intentionally excluded.

### Mandatory Skill Check Rule (Before Starting Any Task)
1. **Check the Quick Trigger Matrix First:** Before planning, editing code, debugging, profiling, or committing any change in SmartDoorCam, every agent MUST match the task type against the **Quick Trigger Matrix** below and apply the corresponding skill checklist(s) automatically.
2. **Project Guardrails Always Take Precedence:** Whenever an upstream `skills.sh` guideline conflicts with SmartDoorCam Rules §1–§9 above, **Rules §1–§9 win unconditionally**:
   - Preserve `WindowsLightPalette` & `ObsidianDarkPalette` (never replace them with Android Dynamic Color).
   - Preserve Frame-0 RTL, `SkeletonSystem` RTL shimmer, `.rtlButtonShimmer(busy)`, `SmartActionDialog` (zero raw `AlertDialog` / `CircularProgressIndicator`), zero emojis, and concentric dock radii (`26/8/18` & `20/8/12`).
   - Preserve **Camera Hardware Safety** (`الكاميرا متوقفة بأمان` on launch, no auto-start, tap Top Bar **"إنهاء الجلسة"** before exiting every emulator test).
   - Preserve **Protocol Scope Lock** (`TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `mobile_player.html` untouched unless explicitly authorized by the user) and **100% Standalone Independence** from Tuya/Smart Life apps.
3. **Local Workspace Installation (`.agents/skills/`):** All 20 curated skills below (including their upstream `references/*.md` guides) are installed directly inside `.agents/skills/<skill-name>/SKILL.md` and pinned in `skills-lock.json`, so Antigravity auto-discovers them in this repository. To refresh or update them later, run `npx skills update` (or any skill's `npx skills add ...` command below).

---

### Quick Trigger Matrix

| Task Type in SmartDoorCam | Required Curated Skill(s) | Primary Target Files / Layers |
| :--- | :--- | :--- |
| Designing or updating Compose UI, Material 3 layouts, dialogs, accessibility | `mobile-android-design`, `edge-to-edge` | `SubPages.kt`, `AppDialogs.kt`, `PersonProfileScreen.kt`, `MainActivity.kt` |
| Optimizing Compose scrolling, jank, recomposition, shimmer, Lazy lists/grids (§6.1–§6.2) | `jetpack-compose-performance`, `android-profiler` | `SubPages.kt`, `SkeletonSystem.kt`, `PersonProfileScreen.kt`, `MainActivity.kt` |
| Managing network data budget, TLS pooling, video chunk cache & background bursts (§6.3–§6.4) | `kotlin-coroutines-flows`, `anr-audit-and-fix`, `android-profiler` | `DataBudgetPolicy.kt`, `HeadlessBurstPolicy.kt`, `VideoChunkCacheEngine.kt`, `LanTlsTrust.kt`, `DoorRepository.kt`, `AlertMonitorService.kt` |
| Event visit coalescing, silent-shadow hygiene & Night-IR person/face detection (§6.5) | `onnx-vision-deploy`, `android-clean-architecture`, `kotlin-testing` | `SmartEventAndNightVisionPolicy.kt`, `OnDeviceVisionEngine.kt`, `HeadlessBurstPolicy.kt`, `HeadlessBurstCoordinator.kt`, `LocalMediaStore.kt` |
| Structuring pure-Kotlin domain engines, repositories, or local stores | `android-clean-architecture` | `PersonProfileEngine.kt`, `FaceAiEngine.kt`, `DoorRepository.kt`, `LocalMediaStore.kt` |
| Writing or auditing Coroutines, `StateFlow`, search debouncing, background polling | `kotlin-coroutines-flows` | `DoorRepository.kt`, `AlertMonitorService.kt`, `HeadlessBurstCoordinator.kt`, `MainActivity.kt` |
| Diagnosing UI freezes, main-thread disk/crypto stalls, or ANR traces | `anr-audit-and-fix`, `android-profiler` | `MainActivity.kt`, `LocalMediaStore.kt`, `AlertMonitorService.kt`, `SubPages.kt` |
| Modifying `AndroidManifest.xml`, Intents, `PendingIntent`, BroadcastReceivers, FileProvider | `android-intent-security`, `android-permissions-security` | `AndroidManifest.xml`, `SmartNotificationCenter.kt`, `BackgroundSurvivalWorker.kt`, `DoorRepository.kt` |
| Touching App Lock, Biometrics, PIN/Keystore encryption, LAN TLS, or privacy storage | `mobile-security-coder` | `SecurityCrypto.kt`, `LocalMediaStore.kt`, `MainActivity.kt`, `LocalTuyaBridgeServer.kt` |
| Working on Firebase FCM Zero-Knowledge E2EE (`SDCM1:`/`SDCK1:`), multi-device roles, or Rust relay (§9) | `mobile-security-coder`, `android-intent-security`, `android-permissions-security`, `android-clean-architecture`, `kotlin-testing` | `FcmPrivacyEngine.kt`, `FcmFamilyKeyManager.kt`, `SmartDoorCamMessagingService.kt`, `SettingsFcmFamilyCard.kt`, `AlertMonitorService.kt`, `rust-app/src/fcm.rs` |
| Auditing or updating WebView `@JavascriptInterface` or local bridge calls | `auditing-mobile-webview-bridge-exposure`, `webview-footguns` | `MainActivity.kt`, `LocalTuyaBridgeServer.kt`, `assets/mobile_player.html` |
| Modifying ONNX models, YuNet/SFace/YOLOv8 preprocessing, or inference parity | `onnx-vision-deploy` | `FaceAiEngine.kt`, `OnDeviceVisionEngine.kt` |
| Investigating any bug, crash, recognition mismatch, or screen-off failure | `systematic-debugging` | Entire repository |
| Writing JVM unit tests, TDD, or Compose/emulator UI verification | `kotlin-testing`, `compose-ui-testing-patterns` | `app/src/test/kotlin/.../*.kt`, emulator UI checks |
| Reviewing diffs, claiming completion, or committing changes to Git | `verification-before-completion`, `requesting-code-review`, `git-workflow-and-versioning` | All changed files, `PROGRESS.md`, Git history |
| Diagnosing or (when explicitly approved) tuning WebView WebRTC signaling/ICE/TURN | `webrtc`, `webview-footguns` | `assets/mobile_player.html` *(Protocol Scope Lock applies)* |

---

### Detailed Practical Guide per Skill

#### Category 1: Android, Kotlin, Jetpack Compose & Material 3 UI

##### 1. `mobile-android-design`
- **Official Link:** `https://www.skills.sh/wshobson/agents/mobile-android-design` (`wshobson/agents`)
- **Install Command:** `npx skills add https://github.com/wshobson/agents --skill mobile-android-design`
- **Value in SmartDoorCam:** Governs Material 3 component structure, state hoisting, accessibility, touch targets, and dark/light theme hygiene across `SubPages.kt`, `PersonProfileScreen.kt`, `AppDialogs.kt`, and `MainActivity.kt`.
- **When to Use (Triggers):** Building new screens/cards/sheets, refactoring Compose state ownership, auditing accessibility or touch targets, or adding new Navigation/tab controls.
- **Actionable Checklist:**
  - Read colors strictly from SmartDoorCam's `AppPalette` (`WindowsLightPalette` / `ObsidianDarkPalette`) rather than hardcoded hex values so Light/Dark parity stays automatic (do NOT override brand palettes with Dynamic Color).
  - Hoist state cleanly for testability; use `remember` and `rememberSaveable` appropriately to survive configuration changes.
  - Enforce `>= 48.dp` touch targets on all interactive controls and provide clear Arabic `contentDescription` / semantics on icons and buttons.
  - Use `LazyColumn` / `LazyVerticalGrid` (never `Column`) for dynamic lists/grids; stabilize lambdas and cancel side effects via `DisposableEffect`.

##### 2. `jetpack-compose-performance`
- **Official Link:** `https://www.skills.sh/android/skills/jetpack-compose-performance` (`android/skills` — Official Android)
- **Install Command:** `npx skills add https://github.com/android/skills --skill jetpack-compose-performance`
- **Value in SmartDoorCam:** Directly protects 60fps scroll fluidity across `EventsPage`, `RecordingsPage`, `FacesPage`, `PersonProfileScreen`, and `SkeletonSystem.kt`.
- **When to Use (Triggers):** Adding/modifying Lazy lists or grids, shimmer/animations, custom modifiers, `CompositionLocal` reads, or diagnosing recomposition spikes and scroll jank.
- **Actionable Checklist:**
  - Defer fast-changing reads (scroll offsets, shimmer progress, zoom/pan) to lambda modifiers (`Modifier.offset { ... }`, `Modifier.graphicsLayer { ... }`, `drawBehind { ... }`) so 0 recompositions fire per frame.
  - Prohibit backwards writes (`Read -> Write` across Compose phases); use `derivedStateOf` for thresholded scroll/pagination triggers.
  - Provide primitive stable `key` AND `contentType` on every `LazyColumn` / `LazyRow` / `LazyVerticalGrid` item; use `itemsIndexed` instead of `list.indexOf`; resolve `CompositionLocal`s in parent scopes rather than per list row.
  - Avoid `onGloballyPositioned` Snapshot state writes (use draw-time refs like `ShimmerFloatRef` or `onPlaced`/`onLayoutRectChanged`) and avoid `BoxWithConstraints`/`SubcomposeLayout` in hot list paths.
  - Profile/benchmark major frame-time claims on release/R8 builds when evaluating runtime speedups alongside debug emulator checks.

##### 3. `edge-to-edge`
- **Official Link:** `https://www.skills.sh/android/skills/edge-to-edge` (`android/skills` — Official Android)
- **Install Command:** `npx skills add https://github.com/android/skills --skill edge-to-edge`
- **Value in SmartDoorCam:** Prevents status-bar, navigation-bar, floating-dock, and soft-keyboard (IME) overlap across `MainActivity.kt`, `SubPages.kt`, `AppDialogs.kt`, and `AndroidManifest.xml` on Android 15+ (`targetSdk >= 35`).
- **When to Use (Triggers):** Modifying `MainActivity` window setup, `Scaffold` / `FloatingNavDock` spacing, scrollable forms with `OutlinedTextField`, or bottom sheets/dialogs containing text inputs.
- **Actionable Checklist:**
  - Call `enableEdgeToEdge()` before `setContent` in every `Activity` and declare `android:windowSoftInputMode="adjustResize"` in `AndroidManifest.xml`.
  - Apply window insets using a **single** method to avoid double padding: pass `Scaffold` `innerPadding` into `LazyColumn(contentPadding = innerPadding)` paired with `.consumeWindowInsets(innerPadding)`.
  - Never pad the outer parent container around Material 3 app bars or adaptive scaffolds; apply insets inside inner content screens.
  - For forms with keyboard input (`SmartActionDialog`, `CorrectPersonAttributionDialog`, Settings inputs), place `imePadding()` *before* `verticalScroll()` so text fields stay visible above the IME.

##### 4. `android-clean-architecture`
- **Official Link:** `https://www.skills.sh/affaan-m/ecc/android-clean-architecture` (`affaan-m/ecc`)
- **Install Command:** `npx skills add https://github.com/affaan-m/ecc --skill android-clean-architecture`
- **Value in SmartDoorCam:** Keeps core business logic (`PersonProfileEngine.kt`, `FaceRecognitionMath`, `ActiveCorrectionPolicy`, `HeadlessBurstPolicy`, `EventsEngine`, `DoorSecurityGate`) 100% pure-Kotlin and JVM-testable while isolating Android/disk I/O inside `LocalMediaStore.kt` and orchestration inside `DoorRepository.kt`.
- **When to Use (Triggers):** Introducing a new feature domain, splitting heavy logic out of `SubPages.kt` / `MainActivity.kt`, or designing new repository/store APIs.
- **Actionable Checklist:**
  - Keep pure domain models, policies, scoring math, and analytics free of Android framework classes (`Context`, `Bitmap`, `org.json`) so they run directly in fast JVM unit tests (`testDebugUnitTest`).
  - Keep strict one-way dependency flow: UI (`SubPages.kt` / `PersonProfileScreen.kt`) -> Orchestration (`DoorRepository.kt`) -> Domain (`*Engine.kt` / `*Policy.kt`) & Encrypted Storage (`LocalMediaStore.kt`).
  - Expose clean immutable data models and typed result objects (e.g., `FaceAttributionCorrectionResult`) rather than raw maps or nullable primitives.

---

#### Category 2: Performance, Profiling, Coroutines & Background Reliability

##### 5. `kotlin-coroutines-flows`
- **Official Link:** `https://www.skills.sh/affaan-m/ecc/kotlin-coroutines-flows` (`affaan-m/ecc`)
- **Install Command:** `npx skills add https://github.com/affaan-m/ecc --skill kotlin-coroutines-flows`
- **Value in SmartDoorCam:** Prevents coroutine leaks, main-thread blocking, cancellation bugs, and race conditions across `MainActivity.kt`, `DoorRepository.kt`, `SubPages.kt`, `AlertMonitorService.kt`, and `HeadlessBurstCoordinator.kt`.
- **When to Use (Triggers):** Writing async operations, thumbnail decode queues, search/filter pipelines, background polling loops, or `StateFlow` / `SharedFlow` state holders.
- **Actionable Checklist:**
  - Strictly forbid `GlobalScope`; tie coroutines to structured scopes (`lifecycleScope`, `rememberCoroutineScope`, `LaunchedEffect`, or explicit supervised service scopes cancelled in `onDestroy`).
  - Dispatch CPU work (ONNX inference, sorting/grouping, bitmap scaling) to `Dispatchers.Default` and disk/AES/network I/O to `Dispatchers.IO`; use `coroutineScope` for parallel loads and `supervisorScope` when sibling failures must stay isolated.
  - Call `ensureActive()` inside long loops, clean up native/file resources in `try/finally`, and **never** swallow `CancellationException`.
  - Never mutate collections inside `MutableStateFlow` (always emit new immutable `.copy(...)` snapshots); use `debounce(300).distinctUntilChanged().flatMapLatest` for search inputs and `SharingStarted.WhileSubscribed(5_000)` for UI `stateIn` flows.

##### 6. `anr-audit-and-fix`
- **Official Link:** `https://www.skills.sh/android/skills/anr-audit-and-fix` (`android/skills` — Official Android)
- **Install Command:** `npx skills add https://github.com/android/skills --skill anr-audit-and-fix`
- **Value in SmartDoorCam:** Guards against main-thread Keystore/AES locks, `SharedPreferences` synchronous disk writes, broadcast-receiver stalls, and WebView/View thread violations in `MainActivity.kt`, `LocalMediaStore.kt`, `AlertMonitorService.kt`, and `BackgroundSurvivalWorker.kt`.
- **When to Use (Triggers):** Auditing hot startup/resume paths, investigating UI freezes or ANR reports, touching `BroadcastReceiver.onReceive`, or mutating Android `View`s (`WebView`, `SurfaceView`) from background callbacks.
- **Actionable Checklist:**
  - **Path A (Static Audit):** For every suspected blocking call, (1) prove the executing thread by tracing all callers, (2) prove the call can block (disk I/O, IPC, synchronized lock contention like `ioLock`, `Semaphore.acquire`), and (3) grade and fix confirmed main-thread blockers.
  - Flag any off-main-thread mutation of an attached Android `View` as a **Sync Barrier Leak ANR risk** (not just a crash risk) and route it strictly onto the Main thread.
  - **Path B (Trace Diagnosis):** Base ANR root cause strictly on thread-dump/trace evidence; implement app fixes only for `APP_DEFECT` or `APP_RESOURCE_OVERLOAD`, distinguishing them from `EXTERNAL_BOTTLENECK`.

##### 7. `android-profiler`
- **Official Link:** `https://www.skills.sh/android/skills/android-profiler` (`android/skills` — Official Android)
- **Install Command:** `npx skills add https://github.com/android/skills --skill android-profiler`
- **Value in SmartDoorCam:** Guides systematic Perfetto tracing and memory/CPU profiling for cold startup latency, `EventsPage`/`RecordingsPage` scroll jank, ONNX native heap growth, and background service wakeups.
- **When to Use (Triggers):** Investigating frame drops, cold-start regressions, PSS/native memory growth (`FaceAiEngine` / `NativeHeadlessWebRtcClient`), or validating performance optimization cycles.
- **Actionable Checklist:**
  - Capture concrete baseline and post-fix evidence (`dumpsys gfxinfo com.example.smartdoorcam framestats`, `dumpsys meminfo com.example.smartdoorcam`, or Perfetto system/heap/CPU traces via USB/ADB).
  - Analyze cold startup, thread contention, frame deadlines (`p50`/`p90`/`p95`/`p99`, missed vsyncs), and Java/native heap deltas before concluding an optimization worked.
  - Keep camera hardware in Safe Standby (`الكاميرا متوقفة بأمان`) during UI/scroll profiling runs and tap **"إنهاء الجلسة"** before exiting.

---

#### Category 3: Mobile Security, IPC, Permissions & WebView Bridge Hardening

##### 8. `android-intent-security`
- **Official Link:** `https://www.skills.sh/android/skills/android-intent-security` (`android/skills` — Official Android)
- **Install Command:** `npx skills add https://github.com/android/skills --skill android-intent-security`
- **Value in SmartDoorCam:** Hardens `AndroidManifest.xml`, `SmartNotificationCenter.kt` notification actions, `BootReceiver`, `BackgroundPollReceiver`, and `DoorRepository.kt` `FileProvider` sharing intents.
- **When to Use (Triggers):** Adding or modifying any `Intent`, `PendingIntent`, `BroadcastReceiver`, `Service`, `ContentProvider`, or deep-link / `onNewIntent` handler.
- **Actionable Checklist:**
  - Default every `PendingIntent` to `PendingIntent.FLAG_IMMUTABLE`; if `FLAG_MUTABLE` is strictly required, ALWAYS bind an explicit component/package (never implicit mutable `PendingIntent`).
  - Mark internal receivers/services/providers `android:exported="false"`, register dynamic internal receivers with `RECEIVER_NOT_EXPORTED`, and use Kotlin `Flow`/`SharedFlow` instead of deprecated `LocalBroadcastManager`.
  - Never forward nested `Intent` extras without `IntentSanitizer` (`sanitizeByThrowing()` / `sanitizeByFiltering()`) or explicit component allowlisting + stripping `FLAG_GRANT_*_URI_PERMISSION`.
  - Verify cross-process IPC callers via `Binder.getCallingUid()` / signing certificate hash (fail closed when `callingUid == Process.myUid()`).

##### 9. `android-permissions-security`
- **Official Link:** `https://www.skills.sh/android/skills/android-permissions-security` (`android/skills` — Official Android)
- **Install Command:** `npx skills add https://github.com/android/skills --skill android-permissions-security`
- **Value in SmartDoorCam:** Secures runtime permission flows (`POST_NOTIFICATIONS`, `RECORD_AUDIO`, `SCHEDULE_EXACT_ALARM`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`), Photo Picker multi-select face import, and `FileProvider` URI grants across `AndroidManifest.xml`, `MainActivity.kt`, `BatteryOptimizationHelper.kt`, and `SubPages.kt`.
- **When to Use (Triggers):** Requesting any Android permission, updating `AndroidManifest.xml` permissions or `<provider>` paths, or sharing/exporting media URIs.
- **Actionable Checklist:**
  - Use `ActivityResultContracts` and prefer zero-permission Android Photo Picker (`PickVisualMedia` / `PickMultipleVisualMedia`) whenever selecting gallery photos.
  - Never cache permission grant status in memory — always re-check live OS status on `ON_RESUME` (e.g., `BatteryOptimizationHelper.refresh()`).
  - Eliminate wildcard `<grant-uri-permission android:pathPrefix="/" />`; restrict `FileProvider` paths strictly to dedicated export subdirectories and revoke temporary grants when finished.
  - Never use `checkCallingOrSelfPermission()` / `enforceCallingOrSelfPermission()` in Services (Confused Deputy vulnerability); use `checkCallingPermission()` / `enforceCallingPermission()` and verify callers via `Binder.getCallingUid()` + `PackageManager.hasSigningCertificate()`.

##### 10. `mobile-security-coder`
- **Official Link:** `https://www.skills.sh/sickn33/agentic-awesome-skills/mobile-security-coder` (`sickn33/agentic-awesome-skills`)
- **Install Command:** `npx skills add https://github.com/sickn33/agentic-awesome-skills --skill mobile-security-coder`
- **Value in SmartDoorCam:** Reinforces AES-256-GCM local encryption, Android Keystore DEK safety, PBKDF2 PIN + Biometric `AppLockOverlay`, `FLAG_SECURE`, LAN TLS pinning, and log hygiene in `SecurityCrypto.kt`, `LocalMediaStore.kt`, `FaceSyncManager.kt`, and `MainActivity.kt`.
- **When to Use (Triggers):** Modifying encryption, PIN/biometric authentication, backup/export bundles (`SDCF3:`/`SDC2:`), network TLS/pinning, or error logging.
- **Actionable Checklist:**
  - Keep all sensitive face crops, embeddings, contrastive negatives, events, and credentials encrypted via Android Keystore (`SecurityCrypto`) and excluded from cloud/ADB backups; never log tokens, secrets, PINs, or unmasked credentials.
  - Use Android OS biometric/key APIs — never store raw biometric templates; validate and sanitize all external inputs (QR/clipboard bundles, filenames, query params).
  - Enforce validated `https://` endpoints; treat TLS certificate pinning with explicit rotation/recovery paths and **never** disable TLS verification to bypass a pin mismatch.
  - Keep WebView hardened (no arbitrary `file://` access, no untrusted remote script injection, strict local origin scoping, clean cache/temp file hygiene).

##### 11. `auditing-mobile-webview-bridge-exposure`
- **Official Link:** `https://www.skills.sh/unboundcompute/security-agent-skills/auditing-mobile-webview-bridge-exposure` (`unboundcompute/security-agent-skills`)
- **Install Command:** `npx skills add https://github.com/unboundcompute/security-agent-skills --skill auditing-mobile-webview-bridge-exposure`
- **Value in SmartDoorCam:** Audits every `@JavascriptInterface` method bridging `assets/mobile_player.html` and `MainActivity.kt` / `LocalTuyaBridgeServer.kt` to guarantee zero untrusted-origin exposure.
- **When to Use (Triggers):** Adding, editing, or reviewing any `@JavascriptInterface` method, WebView `shouldOverrideUrlLoading`, or local loopback bridge endpoint.
- **Actionable Checklist:**
  - Enumerate every exposed `@JavascriptInterface` method and classify its sink sensitivity (door control, snapshots/recordings, signaling, config reads).
  - Verify strict origin confinement: confirm the WebView only loads trusted local app assets / loopback origin, blocks arbitrary redirects, third-party iframes, and mixed content.
  - Validate caller origin and sanitize every parameter passed from JS into Kotlin before executing any state-changing or file-system action.

---

#### Category 4: On-Device AI & Computer Vision (ONNX)

##### 12. `onnx-vision-deploy`
- **Official Link:** `https://www.skills.sh/obendidi/trackflow/onnx-vision-deploy` (`obendidi/trackflow`)
- **Install Command:** `npx skills add https://github.com/obendidi/trackflow --skill onnx-vision-deploy`
- **Value in SmartDoorCam:** Prevents silent accuracy regressions in `FaceAiEngine.kt` (YuNet face detection + SFace 128-D embeddings) and `OnDeviceVisionEngine.kt` (YOLOv8 person/vehicle detection, night-IR preprocessing, active correction embedding extraction).
- **When to Use (Triggers):** Updating ONNX models, changing image resize/letterbox/color/normalization preprocessing, tuning confidence/IoU/cosine thresholds, or changing ONNX Runtime Execution Providers.
- **Actionable Checklist:**
  - **Training-Matched Preprocessing:** Verify exact channel order (BGR vs RGB), scaling (`[0,1]` vs `[0,255]` vs mean/std), and aspect-preserving letterboxing + coordinate unletterboxing (YOLO) vs stretched input expectations — never assume defaults match silently.
  - **Numerical Parity Check:** Whenever changing preprocessing or Execution Providers, compare against CPU reference across `>= 5` diverse frames (day, night-IR, doorway edge, tilted faces): verify matched detection `IoU >= 0.90` and embedding cosine similarity `>= 0.99`.
  - **Detect Silent Fallbacks & Thermal Drift:** Log/surface Execution Provider placement errors loudly rather than silently degrading, and avoid drawing latency conclusions from thermally throttled back-to-back runs.

---

#### Category 5: Testing, Systematic Debugging, Verification, Code Review & Git

##### 13. `systematic-debugging`
- **Official Link:** `https://www.skills.sh/obra/superpowers/systematic-debugging` (`obra/superpowers`)
- **Install Command:** `npx skills add https://github.com/obra/superpowers --skill systematic-debugging`
- **Value in SmartDoorCam:** Eliminates shotgun patching on complex multi-layer issues (screen-off `AlarmManager` wakeups, H.264 CPU ByteBuffer decoding, ONNX night-IR misses, face attribution bugs, Compose scroll glitches).
- **When to Use (Triggers):** Every bug report, test failure, crash, unexpected behavior, or field-test regression — BEFORE editing a single line of production code.
- **Actionable Checklist:**
  - **Iron Law:** `NO FIXES WITHOUT ROOT CAUSE INVESTIGATION FIRST` — symptom band-aids are forbidden.
  - **Phase 1 (Root Cause):** Read complete errors/stack traces/`logcat`, reproduce reliably, check recent `git diff`, trace bad data backward to its origin across component boundaries.
  - **Phase 2–3 (Compare & Hypothesize):** Compare against working paths, state one explicit hypothesis, and test one minimal variable at a time.
  - **Phase 4 (Fix & 3-Failure Stop Rule):** Write a failing regression test first, apply one targeted fix, verify cleanly; if `>= 3` fix attempts fail, **STOP** and re-evaluate the underlying architecture with the user before attempting Fix #4.

##### 14. `verification-before-completion`
- **Official Link:** `https://www.skills.sh/obra/superpowers/verification-before-completion` (`obra/superpowers`)
- **Install Command:** `npx skills add https://github.com/obra/superpowers --skill verification-before-completion`
- **Value in SmartDoorCam:** Guarantees every claimed build, unit test suite, static guardrail audit, and emulator check is backed by fresh command execution and observed output.
- **When to Use (Triggers):** Before ANY completion claim, `git commit`, APK handoff, or summary report.
- **Actionable Checklist:**
  - **Iron Law:** `NO COMPLETION CLAIMS WITHOUT FRESH VERIFICATION EVIDENCE`.
  - Execute the **5-Step Gate Function:** `IDENTIFY` exact proving command -> `RUN` full fresh command -> `READ` full output & exit code -> `VERIFY` zero failures/warnings -> `CLAIM` with concrete evidence attached.
  - Never rely on stale runs, partial checks, or unverified subagent claims (always check `git diff` and exit codes independently); eliminate hedging ("should work", "probably passes").

##### 15. `kotlin-testing`
- **Official Link:** `https://www.skills.sh/affaan-m/ecc/kotlin-testing` (`affaan-m/ecc`)
- **Install Command:** `npx skills add https://github.com/affaan-m/ecc --skill kotlin-testing`
- **Value in SmartDoorCam:** Guides fast, deterministic JVM unit tests in `SecurityHardeningTest.kt`, `TimelineAndZoomTest.kt`, `PersonProfileAndLearningTest.kt`, and `HeadlessBurstPolicyTest.kt`.
- **When to Use (Triggers):** Adding new pure-Kotlin algorithms, security gates, face matching/unlearning policies, or regression tests for fixed bugs.
- **Actionable Checklist:**
  - Follow `RED -> GREEN -> REFACTOR`: write a failing test exposing the requirement/bug first, implement the minimal fix, verify green, then refactor cleanly.
  - Isolate coroutine/clock/I/O dependencies with fakes and deterministic timestamps rather than real wall-clock sleeps.
  - **Windows Workspace Note:** Because `d:\كميرا` contains non-ASCII Arabic characters (which breaks JDK 17 `@argfile` test classpath on Windows), ALWAYS run Gradle unit tests through an ASCII drive alias:
    `subst S: "d:\كميرا"; Push-Location "S:\android-app"; .\gradlew.bat assembleDebug compileDebugUnitTestKotlin testDebugUnitTest --no-daemon --no-configuration-cache; $ec = $LASTEXITCODE; Pop-Location; subst S: /D; exit $ec`

##### 16. `compose-ui-testing-patterns`
- **Official Link:** `https://www.skills.sh/chrisbanes/skills/compose-ui-testing-patterns` (`chrisbanes/skills`)
- **Install Command:** `npx skills add https://github.com/chrisbanes/skills --skill compose-ui-testing-patterns`
- **Value in SmartDoorCam:** Guides minimal-seam UI testing and emulator visual verification for `SubPages.kt`, `AppDialogs.kt`, `PersonProfileScreen.kt`, and `SkeletonSystem.kt`.
- **When to Use (Triggers):** Verifying Compose UI states, dialogs, RTL layouts, Light/Dark parity, or emulator end-to-end interactions.
- **Actionable Checklist:**
  - Pick the narrowest test seam that proves the contract: pure state-holder JVM unit test for logic, `createComposeRule` for isolated composables, and focused emulator smoke/UI-Automator checks for full-screen Light/Dark & OS flows.
  - Synchronize through Compose (`runOnIdle`, `waitForIdle`, bounded `waitUntil`) rather than flaky `Thread.sleep`; assert by visible Arabic text/semantics and do not broaden production APIs solely for tests.
  - On emulator visual checks, always verify Safe Standby (`الكاميرا متوقفة بأمان`), Light & Dark modes, `logcat` zero crashes, and tap **"إنهاء الجلسة"** before exiting.

##### 17. `requesting-code-review`
- **Official Link:** `https://www.skills.sh/obra/superpowers/requesting-code-review` (`obra/superpowers`)
- **Install Command:** `npx skills add https://github.com/obra/superpowers --skill requesting-code-review`
- **Value in SmartDoorCam:** Enforces disciplined diff-based self/subagent review before landing multi-file features across Android and Rust.
- **When to Use (Triggers):** After completing a feature cycle, complex bug fix, security change, or before committing major refactors.
- **Actionable Checklist:**
  - Review exact `BASE_SHA..HEAD_SHA` diffs against the user's requirements and SmartDoorCam Guardrails §1–§5 (Protocol Scope Lock, zero raw `AlertDialog`/`CircularProgressIndicator`/emojis, zero Tuya app bridges).
  - Triage findings strictly as **Critical** (fix immediately), **Important** (fix before proceeding), and **Minor** (track or polish); never skip review because a diff looks small.

##### 18. `git-workflow-and-versioning`
- **Official Link:** `https://www.skills.sh/addyosmani/agent-skills/git-workflow-and-versioning` (`addyosmani/agent-skills`)
- **Install Command:** `npx skills add https://github.com/addyosmani/agent-skills --skill git-workflow-and-versioning`
- **Value in SmartDoorCam:** Keeps `master` always green and deployable with atomic, secret-free commits and clear `PROGRESS.md` audit trails.
- **When to Use (Triggers):** Every `git add` / `git commit`, multi-cycle autonomous feature work, and release packaging.
- **Actionable Checklist:**
  - Follow the **Save Point Pattern**: `Implement slice -> Build & Test -> Verify -> Atomic Commit -> Next slice`.
  - Use conventional commit prefixes (`feat(android):`, `fix(android):`, `docs(agents):`, `refactor:`) focusing on *why*, keeping one logical change per commit.
  - Before every commit, inspect `git status --short` and `git diff --staged`, confirm zero secrets/credentials/ignored private face folders (`local_tuya_faces_review/`) are staged, and verify tests pass cleanly.

---

#### Category 6: Lightweight WebView & WebRTC (`mobile_player.html`)

##### 19. `webview-footguns`
- **Official Link:** `https://www.skills.sh/maxrave-dev/kotlin-footguns/webview-footguns` (`maxrave-dev/kotlin-footguns`)
- **Install Command:** `npx skills add https://github.com/maxrave-dev/kotlin-footguns --skill webview-footguns`
- **Value in SmartDoorCam:** Eliminates the 3 nastiest production Android/Compose WebView traps affecting `MainActivity.kt`'s embedded `mobile_player.html` player on mid-range phones.
- **When to Use (Triggers):** Touching `AndroidView` WebView hosting, `WebViewClient`, `CookieManager`, or diagnosing WebView startup freezes or silent native crashes.
- **Actionable Checklist:**
  - **Off-Main-Thread Warm-Up:** Remember the first `WebView` or `android.webkit` call loads native libraries on the calling thread; guard startup behind a placeholder/standby stage so cold launch stays fast.
  - **Handle `onRenderProcessGone`:** Every `WebViewClient` MUST override `onRenderProcessGone` returning `true` and cleanly replace/recreate the dead `WebView` instance rather than calling `reload()` (an unhandled renderer crash kills the entire Android process with zero JVM stack trace).
  - **Compose `AndroidView` Lifecycle:** Catch missing/broken WebView provider exceptions safely, explicitly call `webView.destroy()` on `DisposableEffect` exit (and on setup failure), and avoid blocking `CookieManager.flush()` or null `getCookie()` NPEs.

##### 20. `webrtc`
- **Official Link:** `https://www.skills.sh/claude-dev-suite/claude-dev-suite/webrtc` (`claude-dev-suite/claude-dev-suite`)
- **Install Command:** `npx skills add https://github.com/claude-dev-suite/claude-dev-suite --skill webrtc`
- **Value in SmartDoorCam:** Browser-level `RTCPeerConnection` / STUN-TURN / SDP-ICE / `connectionstatechange` reference for diagnosing live-stream audio/video inside `assets/mobile_player.html` *(strictly read-only unless the user explicitly authorizes editing `mobile_player.html` — Protocol Scope Lock §3 still applies)*.
- **When to Use (Triggers):** Diagnosing WebView ICE/STUN/TURN relay failures, `connectionstatechange` drops, or media track handling in `mobile_player.html` (only when authorized).
- **Actionable Checklist:**
  - Verify both STUN and authenticated TURN relay servers are configured for 4G/CGNAT traversal without breaking direct LAN/Wi-Fi paths.
  - Monitor `connectionstatechange` and `iceconnectionstatechange` cleanly; never run unbounded retry loops that exhaust Tuya camera P2P slots.
  - Handle `getUserMedia` permission/device denials (`NotAllowedError`, `NotFoundError`) gracefully with Arabic UI feedback (e.g., two-way talk audio fallback).

---

### Documented `skills.sh` Coverage Gaps (Covered Internally by SmartDoorCam Rules)
During direct inspection of `https://www.skills.sh/`, the following Android-specific domains had **no dedicated skill** on the directory and therefore remain governed directly by SmartDoorCam's built-in permanent rules above and in `.agents/rules/`:
- **Jetpack Compose Arabic RTL & RTL Shimmer:** Only web/CSS/Flutter/RN RTL skills exist on `skills.sh` -> governed by **Rule §1 & §4** (`SkeletonSystem.kt`, `SmartActionDialog`, Frame-0 `LayoutDirection.Rtl`).
- **Android Foreground Services, Exact Alarms & `WorkManager` Survival:** No official Android skill exists on `skills.sh` -> governed by **Rule §5** (`AlertMonitorService.kt`, `BackgroundPollReceiver`, `MonitorWatchdogWorker`, `BatteryOptimizationHelper.kt`).
- **Android Keystore / AES-256-GCM File Encryption:** No dedicated Android cryptography skill exists on `skills.sh` -> governed by `SecurityCrypto.kt`, `LocalMediaStore.kt`, and `mobile-security-coder` principles.
- **Android-Native `onnxruntime-android` & `org.webrtc` Kotlin Bindings:** No dedicated Android Kotlin skills exist on `skills.sh` -> use `onnx-vision-deploy` for ONNX preprocessing/parity checks and SmartDoorCam's verified Zero-EGL ByteBuffer architecture in `NativeHeadlessWebRtcClient.kt`.



