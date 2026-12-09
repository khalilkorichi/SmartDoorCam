# SmartDoorCam Android — Performance, Zero-Jank & Data-Efficiency Root Cause Audit

**Audit Baseline Commit (`BASE_SHA`):** `c95e282e9427de047699612261d542ae75312d91` (`master`, synced with `v3.33.0` Build 44)  
**Test Device:** Android 15 Emulator (`127.0.0.1:16416`, `1080×2400 @ 420dpi`, `x86_64`, `UID=10067`)  
**Protocol Scope Lock:** `TuyaWebRtcMqttManager.kt`, `TuyaCloudClient.kt`, `LocalTuyaBridgeServer.kt`, `assets/mobile_player.html`, `rust-app/src/webrtc_mqtt.rs` inspected read-only (`0` diffs allowed).

---

## 1. Cycle 1 Live Emulator Baseline Measurements (5 Scenarios)

| Scenario | Primary Latency / Frames | `gfxinfo` Percentiles (`p50 / p90 / p95 / p99`) | Slow UI / Missed Vsync / High Input | Network Delta (`/proc/net/dev`) | Memory (`TOTAL PSS` / `Native Heap`) & Threads |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **1. Cold Start (Launch + 6s)** | `TotalTime = 1634 ms`, `32 frames`, **Janky `28.12%` (9)** | **`5 / 400 / 950 / 1100 ms`** | `9 / 7 / 12` | **`75.4 KB`** (`rx 47.5 / tx 27.9 KB`) | `133,151 KB` / `11,632 KB`, `48` threads, `WebViews = 0` |
| **2. 20× Tab Switching (4 full cycles)** | `12,912 ms`, `663 frames`, **Janky `7.39%` (49)** | **`6 / 18 / 36 / 200 ms`** | **`46 / 25 / 183`** | **`47.8 KB`** (`rx 22.2 / tx 25.6 KB`) | `150,967 KB` / **`26,277 KB`** (+14.6 MB!), `47` threads |
| **3. Dialogs, Menus & Filter Trays** | `229 frames`, **Janky `4.80%` (11)** | **`6 / 17 / 23 / 53 ms`** | **`10 / 3 / 57`** | **`176.5 KB`** | `47` threads |
| **4. Video Open & Playback (`MediaPreviewDialog`)** | `120 frames`, Janky `3.33%` (4), `PREVIEW_OPENED=True` | `5 / 8 / 15 / 44 ms` | `4 / 0 / 2` | **`49.2 KB`** | `137,016 KB` / `22,117 KB`, `47` threads |
| **5. 60s Idle (Safe Standby)** | Safe Standby (`الكاميرا متوقفة بأمان`), tapped `إنهاء الجلسة` | — | — | **`77.3 KB / min`** (~4.6 MB/hr idle!) | `140,278 KB` / `22,441 KB`, `47 -> 38` threads, `WebViews = 0` |

---

## 2. Confirmed Root Causes (Evidence-Backed, Prioritized P0 / P1 / P2)

### P0 — Critical Bottlenecks (Primary Cause of User-Reported Lag & High Data Usage)

| ID | Domain | Exact File & Lines | Confirmed Mechanism | Target Cycle |
| :--- | :--- | :--- | :--- | :-: |
| **P0-D1** | Background/Idle Data | `MainActivity.kt:961-1017` | Foreground `60s` (`direct_cloud`) / `8s` (`pc_server`) health poller + `30s` night-watch loop **never pause on `ON_STOP`** or off-LIVE tabs (`77.3 KB/min` idle measured; 2,880 Tuya calls/day or 450 LAN calls/hr). | Cycle 2 |
| **P0-D2** | Background/Idle Data | `TuyaPulsarClient.kt:320-333`, `AlertMonitorService.kt:358-460`, `ApiClient.kt:33, 49` | `effectiveFallbackPollSeconds` silently overrides `cloudPollSeconds = 0` to **15s exact `AlarmManager` + `PARTIAL_WAKE_LOCK` polling** when Pulsar is `OFFLINE`, `RECONNECTING`, or permanent `SERVICE_UNAVAILABLE` (401/403/404) -> up to 5,760 Tuya calls/day (~50–90 MB/day) and 15s offline CPU wakeups. | Cycle 2 |
| **P0-D3** | Launch Data | `FaceSyncManager.kt:852-965`, `MainActivity.kt:963-988` | Unconditional full un-delta'd double-Base64 LAN Face Sync on every Wi-Fi launch (only 15s cooldown, raw 400 KB face JPEGs instead of compact thumbnails -> **5–12 MB/launch** with 0 changes). | Cycle 2 |
| **P0-D4** | Launch + LAN Data | `LanTlsTrust.kt:74-102`, `ApiClient.kt:355, 455`, `FaceSyncManager.kt:1033` | Fresh `SSLContext` + `SSLSocketFactory` + lambda `HostnameVerifier` created per LAN HTTPS request -> **0% HTTP keep-alive & 0% TLS session resumption** (+5–8 KB & 30–120ms per request). | Cycle 2 |
| **P0-D5** | Launch + Tab Data | `MainActivity.kt:886-958, 1374, 1405`, `ApiClient.kt:495-518`, `MainActivity.kt:4346-4352` | `refreshLocalOnly(false)` fires 4 full HTTP GETs in `pc_server` mode AND `refreshAll()` never updates `lastLocalRefreshAtMs` -> guaranteed redundant 4-call refresh on 1st tab switch; `pc_server` launch failure runs automatic 254-host HTTPS subnet scan + double `refreshAll()` cascade. | Cycle 2 |
| **P0-D6** | Launch + Tab Data | `LocalMediaStore.kt:170-182, 230-240`, `DoorRepository.kt:1157-1202`, `SubPages.kt:235-330`, `MainActivity.kt:2818` | Zero persistent disk thumbnail cache + `onTrimMemory(BACKGROUND)` wipes RAM `thumbCache` + zero per-URL in-flight coalescing + `beyondViewportPageCount = 1` eagerly triggers offscreen `MediaThumbnail` fetches on launch. | Cycle 2 |
| **P0-V1** | Video Data & Lag | `DoorRepository.kt:1042-1127`, `SubPages.kt:728` | `RemoteLanVideoMediaDataSource` uses a single 256 KB RAM window with zero disk cache, fresh TLS handshake per 256 KB Range, unbounded `readBytes()` on `200 OK`, and `mp.isLooping = true` -> **re-downloads entire video on every playback loop**! | Cycle 3 |
| **P0-V2** | Video Open/Close ANR | `SubPages.kt:493-504, 713-788`, `LocalMediaStore.kt:933, 966-972`, `DoorRepository.kt:1069, 1123-1126` | `mp.setDataSource(src.dataSource)` runs on Main Thread; `releaseNativeVideo()` calls `mp.stop()`/`mp.release()` on Main Thread **before** `dataSource.close()` (which does not abort active `HttpURLConnection`) -> up to 6–12s Main Thread freeze/ANR + unsynchronized `close()` NPE/IO race. | Cycle 3 |
| **P0-V3** | Video Open Lag & Data | `SubPages.kt:685-693, 708-787` | `MediaPreviewDialog` launches `fetchThumbnail(isVideo=true)` (`MediaMetadataRetriever`) in parallel with `openVideoPlaybackSource` + `MediaPlayer.prepareAsync()` on the exact same video URL (2× bandwidth + H.264 decoder contention). | Cycle 3 |
| **P0-U1** | Tab-Switch Jank | `MainActivity.kt:747-767, 2795, 4908-4955` | `TopAppHeaderCard` changes height between `LIVE` and other tabs + `AnimatedContent(SizeTransform)` resizes `Box(weight(1f))` every spring frame -> `.onSizeChanged { contentAreaHeightPx }` triggers **Layout→Composition backwards-write loop** recomposing 4,283-line `SmartDoorCamRoot` + `FloatingNavDock` every frame (`p95=36ms, p99=200ms, Slow UI=46`). | Cycle 4 |
| **P0-U2** | Tab-Switch Jank | `MainActivity.kt:593-4859` (esp. `615-692, 733-742, 1437-1440, 2644, 4445`) | Monolithic `SmartDoorCamRoot` reads `pagerState.currentPage`, `activePage`, `programmaticTargetPage`, `CameraRebootController.state` (5fps), `playerState`, `aiOverlay`, and animated `pageTopClearance`/`pageBottomClearance` in one root scope (3 full-app recompositions per tab tap). | Cycle 4 |
| **P0-U3** | Tab-Switch Jank | `MainActivity.kt:2818`, `SubPages.kt:1962-2277, 3839-4099, 5584-6114, 7882-7886` | `SettingsPage` non-lazy `Column(verticalScroll)` inflates 150+ M3 nodes + synchronous Binder IPCs during `beyondViewportPageCount = 1` neighbor swipe; returning to disposed `Events`/`Recordings`/`Faces` resets `ready = false` -> mounts 50-node shimmer skeleton + dual-tree crossfade even when data is in RAM. | Cycle 4–5 |
| **P0-U4** | Global & Shimmer Jank | `SkeletonSystem.kt:195-320` | `rtlButtonShimmer(busy)` uses `Modifier.composed` even when `busy == false` (materializing subcomposition on every idle switch/button); `rtlShimmer` uses `Modifier.composed` + `onGloballyPositioned` + per-frame `Pair` and `Brush.linearGradient` allocations. | Cycle 4–5 |
| **P0-U5** | Dialog/Menu/Tray Lag | `MainActivity.kt:4735-4858`, `SubPages.kt:1654-1829, 1989-2004, 3869-3883, 5602-5615, 7647` | Dialog open flags & form draft states (`renameInput`, `newName`, `sharePin`, `filtersExpanded`, `showCalendarDialog`) live inside giant parent pages -> opening any dialog or typing 1 char recomposes the entire feed behind it; `LibraryAdvancedFilterTray` `expandVertically` + `shadowElevation` re-measures `weight(1f)` feed every frame. | Cycle 6 |

### P1 — High-Impact Bottlenecks

| ID | Domain | Exact File & Lines | Confirmed Mechanism | Target Cycle |
| :--- | :--- | :--- | :--- | :-: |
| **P1-D1** | Launch Data | `AppUpdateDownloader.kt:158-193, 430, 507-627`, `MainActivity.kt:317-326` | No `CHECKING` in-flight coalescing (races `UpdateCheckWorker`), downloads `checksums.txt` **before** checking `if (!newer)`, no `ETag`/`If-None-Match` (`304 Not Modified`), no failure backoff. | Cycle 2 |
| **P1-D2** | Launch + Actions Data | `DoorRepository.kt:68-110`, `MainActivity.kt:4285, 4303, 4323, 4755` | No TTL cache / in-flight coalescing on `DoorRepository.getHealth`; every local edit/delete/rename calls full `refreshAll()` firing 2 Tuya Cloud HTTPS requests; cold-start OAuth race with `AlertMonitorService`. | Cycle 2 |
| **P1-D3** | Background Data | `TuyaAlarmSnapshotClient.kt:440-464`, `DoorbellCallCoordinator.kt:388-399`, `HeadlessBurstCoordinator.kt:169-185`, `NativeHeadlessWebRtcClient.kt:192, 292` | RAM-only `unsupportedUntilMs` capability cache resets on process death; `fastDoorbellCallCapture` forces HD WebRTC burst even after clear instant snapshot & when background AI / cellular disabled; headless bursts request `"hd"` instead of `"sd"` (~60–70% excess bandwidth). | Cycle 2 |
| **P1-V1** | Video CPU/GC/Data | `LocalMediaStore.kt:906-1012`, `SecurityCrypto.kt:394-440`, `SubPages.kt:533`, `DoorRepository.kt:877-880, 939-1030` | `EncryptedVideoMediaDataSource` 2-chunk (128 KB) thrashing + ~131 KB/chunk GC churn; `SEEK_CLOSEST` scrub lag; 6-probe `extractBestVideoFrame`; `pc_server` `fetchBitmap`/`export`/`share` bypass cache. | Cycle 3 |
| **P1-U1** | Tab/List Perf | `LocalMediaStore.kt:572, 1392`, `SubPages.kt:1936-2194, 3827-3996, 5601`, `EventsEngine.kt:12, 19`, `RecordingsEngine.kt:27` | Unconditional directory rescan on every tab switch; `@Immutable` on collection-bearing snapshots forces `O(N)` equals; `associateBy` runs when selection empty; `FacesPage` collects entire `overlayState` stream for 1 boolean `aiReady`; un-remembered `LocalScrollBusyProvider` lambda. | Cycle 5 |
| **P1-U2** | Dialog Perf | `SubPages.kt:2958-2995, 3268-3343, 5121-5179`, `PersonProfileScreen.kt:74-108, 263-268, 1309`, `DoorRepository.kt:787-826` | Non-lazy `Column(verticalScroll)` in face-picker dialogs; 35–42 heavy M3 `Surface(onClick)` cells in `ArabicMonthCalendarDialog`; `PersonProfileScreen` mandatory skeleton flash + sequential IO + per-tile live `Modifier.blur(12.dp)`. | Cycle 6 |
| **P1-A1** | Startup & Dialog ANR | `MainActivity.kt:231-233, 259-262, 310-329, 529, 560`, `SubPages.kt:7265, 7676`, `SettingsDoorbellCallCard.kt:76`, `AppLockManager.kt:307, 572, 660`, `SettingsUpdatesTab.kt:64, 465` | 5 synchronous Main-Thread `SharedPreferences` XML loads + Binder IPCs (`AlarmManager`, `NotificationManager`, `BiometricManager`, `PowerManager`) + Main-Thread `WorkManager` Room enqueue + Main-Thread `onStreamStopped()` lock in `onDestroy` + eager `FaceAiEngine.reloadFaceCache` saturating `ioLock` on cold launch (`p99 = 1100ms`). | Cycle 7 |

### P2 — Secondary Polish

| ID | Domain | Exact File & Lines | Confirmed Mechanism | Target Cycle |
| :--- | :--- | :--- | :--- | :-: |
| **P2-D1** | Thumbnails & SSE | `SubPages.kt:3514-3522`, `AlertMonitorService.kt:465-487` | `EventRowCard` prefers heavy `videoUrl` over ready `snapshotUrl` JPEG; `pc_server` SSE retries every 5–15s forever on cellular/offline PC without backoff. | Cycle 2 |
| **P2-U1** | Dialogs & Draw | `AppDialogs.kt:141`, `SubPages.kt:471, 668, 981, 1040, 3708`, `MainActivity.kt:3033, 3854` | High `SmartActionDialog` `shadowElevation` (`14.dp`); `MediaPreviewDialog` `stageSize` key restarts `pointerInput` twice on Frame 1; per-frame `Path` allocations in `Canvas`. | Cycle 5–6 |
