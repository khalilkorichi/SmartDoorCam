package com.example.smartdoorcam

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Central Arbitrator & Lifecycle Orchestrator for On-Demand Headless Native WebRTC Bursts:
 * - Guarantees 0 WebRTC sessions during idle polling (>98% camera slot availability).
 * - Prevents any conflict with foreground Live view via instant preemption (`preemptForForegroundSync`).
 * - Enforces a strict 25s hard watchdog, bounded 30s PARTIAL_WAKE_LOCK, and explicit `protocol:302`
 *   disconnect (`silent = false`) in every exit path.
 * - Releases ONNX native sessions after 60s of post-burst idleness to keep background memory minimal.
 */
object HeadlessBurstCoordinator {
    private const val TAG = "HeadlessBurstCoord"

    private val _status = MutableStateFlow(HeadlessBurstStatus())
    val status: StateFlow<HeadlessBurstStatus> = _status.asStateFlow()

    private val burstLock = Any()
    private val burstRunning = AtomicBoolean(false)
    private val foregroundLiveActive = AtomicBoolean(false)
    private val preemptRequested = AtomicBoolean(false)
    private val lastBurstEndMs = AtomicLong(0L)
    private val burstDoneLatchRef = AtomicReference<CountDownLatch?>(null)
    private val activeClientRef = AtomicReference<NativeHeadlessWebRtcClient?>(null)

    private val todayDayOfYear = AtomicInteger(-1)
    private val todayBurstCount = AtomicInteger(0)
    // Rolling 1-hour cellular motion burst timestamps (protects 4G/5G data plans against windy/busy-street loops!)
    private val cellularMotionBurstTimestamps = ArrayDeque<Long>()

    private fun countRecentCellularMotionBursts(nowMs: Long): Int = synchronized(burstLock) {
        val cutoff = nowMs - 3_600_000L
        while (cellularMotionBurstTimestamps.isNotEmpty() && cellularMotionBurstTimestamps.first() < cutoff) {
            cellularMotionBurstTimestamps.removeFirst()
        }
        cellularMotionBurstTimestamps.size
    }

    private fun recordCellularMotionBurst(nowMs: Long) = synchronized(burstLock) {
        val cutoff = nowMs - 3_600_000L
        while (cellularMotionBurstTimestamps.isNotEmpty() && cellularMotionBurstTimestamps.first() < cutoff) {
            cellularMotionBurstTimestamps.removeFirst()
        }
        cellularMotionBurstTimestamps.addLast(nowMs)
    }

    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "HeadlessBurstSched").apply { isDaemon = true }
    }
    private val idleReleaseFuture = AtomicReference<ScheduledFuture<*>?>(null)

    fun isBurstActive(): Boolean = burstRunning.get()

    fun isForegroundLiveActive(): Boolean = foregroundLiveActive.get()

    /** Remaining hardware settle gap after a recently completed headless burst (protects against close_reason=100). */
    fun remainingPostBurstCooldownMs(minGapMs: Long = 750L, nowMs: Long = System.currentTimeMillis()): Long {
        val endMs = lastBurstEndMs.get()
        if (endMs <= 0L) return 0L
        val elapsed = (nowMs - endMs).coerceAtLeast(0L)
        return (minGapMs - elapsed).coerceAtLeast(0L)
    }

    fun recordCloudPoll(nowMs: Long, lastMotionTs: Long, lastDoorbellTs: Long) {
        val timeText = TimeFormatters.format12HourShort("", nowMs / 1000L)
        val motionAgeStr = if (lastMotionTs > 0L) {
            val mins = ((nowMs - lastMotionTs).coerceAtLeast(0L) / 60_000L)
            if (mins == 0L) "آخر حركة الآن" else "آخر حركة قبل ${mins}د"
        } else "لا توجد حركة مسجلة"
        _status.update {
            it.copy(
                lastPollAtMs = nowMs,
                lastMotionSeenAtMs = lastMotionTs.coerceAtLeast(lastDoorbellTs),
                lastPollSummary = "آخر تحقق سحابي: $timeText • $motionAgeStr"
            )
        }
    }

    fun recordCloudPollError(message: String) {
        val nowMs = System.currentTimeMillis()
        val timeText = TimeFormatters.format12HourShort("", nowMs / 1000L)
        _status.update {
            it.copy(
                lastPollAtMs = nowMs,
                lastPollSummary = "$message ($timeText)"
            )
        }
    }

    /** Records an instant Tuya hardware-snapshot + On-Device AI inspection (0 WebRTC sessions burned). */
    fun recordInstantAlarmOutcome(summaryLabel: String, elapsedMs: Long) {
        val nowMs = System.currentTimeMillis()
        incrementTodayBurstCount()
        val secLabel = if (elapsedMs < 1_000L) "أقل من ثانية" else "${(elapsedMs / 1_000L).coerceAtLeast(1L)}ث"
        val isBusyNow = burstRunning.get()
        _status.update {
            it.copy(
                active = if (isBusyNow) it.active else false,
                activeTrigger = if (isBusyNow) it.activeTrigger else null,
                lastBurstAtMs = nowMs,
                lastSkipReason = BurstSkipReason.NONE,
                lastOutcomeLabel = "خامل • 0 جلسات نشطة • فحص فوري: $summaryLabel ($secLabel)",
                totalBurstsToday = todayBurstCount.get(),
                lastDurationMs = elapsedMs.coerceAtLeast(0L)
            )
        }
        scheduleIdleOnnxRelease()
    }

    fun setForegroundLiveActive(active: Boolean) {
        foregroundLiveActive.set(active)
        if (active) {
            cancelIdleOnnxRelease()
        }
    }

    /**
     * Immediately aborts any in-flight background Headless burst (sending explicit `protocol:302`
     * disconnect) so Foreground Live UI or Service shutdown never experiences `close_reason=100`.
     */
    fun preemptForForegroundSync(waitMs: Long = 1_500L): Boolean {
        if (!burstRunning.get()) return false
        preemptRequested.set(true)
        runCatching { activeClientRef.get()?.close() }
        val latch = burstDoneLatchRef.get()
        if (latch != null) {
            runCatching { latch.await(waitMs, TimeUnit.MILLISECONDS) }
        }
        return true
    }

    data class BurstOutcome(
        val executed: Boolean,
        val skipReason: BurstSkipReason = BurstSkipReason.NONE,
        val stopAction: HeadlessBurstAction? = null,
        val detectedFace: Boolean = false,
        val detectedKnownName: String? = null,
        val detectedVehicle: Boolean = false,
        val alertDispatched: Boolean = false,
        val capturedPhotoJpeg: ByteArray? = null,
        val durationMs: Long = 0L,
        val framesDecoded: Int = 0,
        val summaryLabel: String = ""
    )

    /**
     * Executes a single bounded, silent, on-demand Headless WebRTC burst synchronously on a background thread.
     * When [manualTest] is true (strictly user-tapped test button), bypasses cooldown/battery/enabled gates
     * while still strictly enforcing foreground-camera priority, reboot guard, and explicit protocol:302 close.
     */
    fun runBurstSync(
        ctx: Context,
        cfg: ServerConfig,
        creds: TuyaCredentials,
        trigger: BurstTriggerKind,
        doorbellNotifId: Int? = null,
        manualTest: Boolean = false,
        fastDoorbellCallCapture: Boolean = false,
        suppressSilentMotionLog: Boolean = false,
        onLiveVisitorUpdate: ((jpegBytes: ByteArray, knownName: String?, knownRole: String?, knownScorePct: Int?, isKnown: Boolean) -> Unit)? = null,
        onServiceBannerChanged: (String?) -> Unit = {}
    ): BurstOutcome {
        val appCtx = ctx.applicationContext
        val role = cfg.resolvedDeviceRole()
        val roleAllowed = manualTest || if (fastDoorbellCallCapture) {
            MultiDeviceRolePolicy.shouldRunDoorbellBackgroundBurst(role, cfg.operationMode)
        } else {
            MultiDeviceRolePolicy.shouldRunBackgroundHeadlessBurst(role, cfg.operationMode)
        }
        if (!roleAllowed) {
            val skipAr = "متوقف تلقائياً لدور الجهاز (${role.labelAr})"
            Log.d(TAG, "Skipped headless burst due to DeviceRole=$role trigger=$trigger")
            _status.update {
                it.copy(
                    lastSkipReason = BurstSkipReason.DISABLED,
                    lastOutcomeLabel = "خامل • $skipAr"
                )
            }
            return BurstOutcome(executed = false, skipReason = BurstSkipReason.DISABLED, summaryLabel = skipAr)
        }
        runCatching { TuyaWebRtcMqttManager.init(appCtx) }
        runCatching { NetworkStateMonitor.start(appCtx) }
        val now = System.currentTimeMillis()
        val netKind = NetworkStateMonitor.currentKind(appCtx)
        val (batPct, isCharging) = readBatteryState(appCtx)

        val isCellularNow = netKind == NetworkKind.CELLULAR
        val recentCellMotionBursts = if (!manualTest && !fastDoorbellCallCapture && trigger == BurstTriggerKind.MOTION && isCellularNow) {
            countRecentCellularMotionBursts(now)
        } else 0
        val skip = HeadlessBurstPolicy.evaluatePreFlight(
            enabled = if (manualTest || fastDoorbellCallCapture) true else cfg.backgroundHeadlessAiEnabled,
            onDeviceAiEnabled = if (manualTest || fastDoorbellCallCapture) true else cfg.onDeviceAiEnabled,
            trigger = trigger,
            hasActiveSession = TuyaWebRtcMqttManager.hasActiveSession(),
            foregroundLiveRequested = foregroundLiveActive.get(),
            cameraRebooting = CameraRebootController.isRebootingNow(),
            guardCoolingDown = TuyaWebRtcMqttManager.isGuardCoolingDown(),
            isOnline = netKind != NetworkKind.NONE,
            isCellular = isCellularNow,
            allowCellular = if (manualTest || fastDoorbellCallCapture) true else cfg.backgroundHeadlessAllowCellular,
            batteryPct = batPct,
            isCharging = if (manualTest || fastDoorbellCallCapture) true else isCharging,
            minBatteryPct = cfg.backgroundHeadlessMinBatteryPct,
            nowMs = now,
            lastBurstEndMs = if (manualTest || fastDoorbellCallCapture) 0L else lastBurstEndMs.get(),
            recentCellularMotionBurstsLastHour = recentCellMotionBursts
        )
        if (skip != BurstSkipReason.NONE) {
            val skipAr = HeadlessBurstPolicy.arabicSkipLabel(skip)
            Log.d(TAG, "Skipped headless burst trigger=$trigger reason=$skip")
            _status.update {
                it.copy(
                    lastSkipReason = skip,
                    lastOutcomeLabel = "خامل • تم تخطي الفحص: $skipAr"
                )
            }
            return BurstOutcome(executed = false, skipReason = skip, summaryLabel = skipAr)
        }

        if (!burstRunning.compareAndSet(false, true)) {
            return BurstOutcome(executed = false, skipReason = BurstSkipReason.FOREGROUND_ACTIVE, summaryLabel = "فحص آخر جارٍ حالياً")
        }

        cancelIdleOnnxRelease()
        preemptRequested.set(false)
        val doneLatch = CountDownLatch(1)
        burstDoneLatchRef.set(doneLatch)
        val startedAtMs = System.currentTimeMillis()

        // Acquire bounded PARTIAL_WAKE_LOCK strictly for the duration of this 5-20s burst (0 WakeLock when idle!)
        val wakeLock = runCatching {
            val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SmartDoorCam:HeadlessAiBurst")?.apply {
                setReferenceCounted(false)
                acquire(HeadlessBurstPolicy.WAKELOCK_TIMEOUT_MS)
            }
        }.getOrNull()

        var watchdogFuture: ScheduledFuture<*>? = null
        var client: NativeHeadlessWebRtcClient? = null

        val firstFrameLatch = CountDownLatch(1)
        val firstFrameAtMs = AtomicLong(0L)
        val remoteClosed = AtomicBoolean(false)
        val knownConfirmedFrames = AtomicInteger(0)
        val bestKnownSharpnessRef = AtomicReference(0f)
        val knownPersonNameRef = AtomicReference<String?>(null)
        val knownPersonRoleRef = AtomicReference<String?>(null)
        val knownPersonScoreRef = AtomicInteger(0)
        val unknownConfirmedFlag = AtomicBoolean(false)
        val suspiciousActiveFlag = AtomicBoolean(false)
        val motionDetectedFlag = AtomicBoolean(false)
        val vehicleStreak = AtomicInteger(0)
        val vehicleConfirmedFlag = AtomicBoolean(false)
        val personStreak = AtomicInteger(0)
        val personConfirmedFlag = AtomicBoolean(false)
        val maxPersonCount = AtomicInteger(0)
        val nightIrObserved = AtomicBoolean(false)
        val bestFrameJpegRef = AtomicReference<ByteArray?>(null)
        val bestFrameTierRef = AtomicReference(HeadlessFrameTier.NONE)
        val bestFrameSharpnessRef = AtomicReference(0f)
        val frameSelectionLock = Any()
        val deliveredInitialVisitorFrame = AtomicBoolean(false)
        val deliveredKnownVisitor = AtomicBoolean(false)
        val lastEmittedKnownNameRef = AtomicReference<String?>(null)
        val lastEmittedKnownScoreRef = AtomicInteger(0)

        var finalAction: HeadlessBurstAction = HeadlessBurstAction.STOP_NORMAL_TIMEOUT
        var outcomeLabel = "تم الفحص"

        try {
            incrementTodayBurstCount()
            _status.update {
                it.copy(
                    active = true,
                    activeTrigger = trigger,
                    lastOutcomeLabel = if (trigger == BurstTriggerKind.DOORBELL) {
                        "جاري التحقق من زائر الجرس..."
                    } else {
                        "جاري فحص الحركة بالذكاء الاصطناعي..."
                    },
                    totalBurstsToday = todayBurstCount.get()
                )
            }
            onServiceBannerChanged("جاري فحص لقطة الباب بالذكاء الاصطناعي...")

            OnDeviceVisionEngine.init(appCtx)
            OnDeviceVisionEngine.setHeadlessBurstContext(
                active = true,
                doorbellNotifId = if (trigger == BurstTriggerKind.DOORBELL) doorbellNotifId else null,
                bypassFaceCooldown = manualTest || trigger == BurstTriggerKind.DOORBELL,
                suppressFaceNotifications = fastDoorbellCallCapture
            )

            // Absolute 25s hard watchdog so camera slot can NEVER remain locked under any failure!
            watchdogFuture = scheduler.schedule({
                Log.w(TAG, "Hard 25s watchdog triggered — forcing headless teardown")
                preemptRequested.set(true)
                runCatching { activeClientRef.get()?.close() }
            }, HeadlessBurstPolicy.HARD_WATCHDOG_MS, TimeUnit.MILLISECONDS)

            val nightWatchActive = isNightWatchActiveNow(appCtx)

            client = NativeHeadlessWebRtcClient(
                context = appCtx,
                creds = creds,
                preferTurnRelay = cfg.preferTurnRelay,
                onFirstFrame = {
                    firstFrameAtMs.compareAndSet(0L, System.currentTimeMillis())
                    firstFrameLatch.countDown()
                },
                onDecodedFrame = { bmp, jpegBytes ->
                    if (preemptRequested.get() || remoteClosed.get()) return@NativeHeadlessWebRtcClient
                    // NativeHeadlessWebRtcClient already filters blank/corrupt initial frames before delivery
                    val nonBlank = true
                    // Instant-photo first: push the VERY FIRST non-blank doorbell frame to the incoming call UI
                    // BEFORE ONNX Face AI (~300–1200ms) so the visitor appears on screen immediately!
                    if (nonBlank && onLiveVisitorUpdate != null && deliveredInitialVisitorFrame.compareAndSet(false, true)) {
                        runCatching {
                            onLiveVisitorUpdate.invoke(jpegBytes, null, null, null, false)
                        }
                    }
                    val sum = OnDeviceVisionEngine.analyzeHeadlessFrame(appCtx, bmp, jpegBytes)
                    val incomingTier = HeadlessFrameSelector.classifyFrame(
                        nonBlank = nonBlank,
                        knownFaceCount = if (sum.analyzed) sum.knownFaceCount else 0,
                        unknownFaceDetected = sum.analyzed && sum.unknownFaceDetected,
                        motionInRoi = sum.analyzed && sum.motionInRoi,
                        vehicleCandidate = sum.analyzed && sum.vehicleCandidate,
                        personCandidate = sum.analyzed && sum.personCandidate
                    )
                    val incomingSharp = if (sum.analyzed) sum.primaryKnownSharpness else 0f
                    synchronized(frameSelectionLock) {
                        if (HeadlessFrameSelector.shouldReplace(
                                currentTier = bestFrameTierRef.get(),
                                currentSharpness = bestFrameSharpnessRef.get(),
                                incomingTier = incomingTier,
                                incomingSharpness = incomingSharp
                            )
                        ) {
                            bestFrameJpegRef.set(jpegBytes)
                            bestFrameTierRef.set(incomingTier)
                            bestFrameSharpnessRef.set(incomingSharp)
                        }
                    }
                    if (nonBlank && onLiveVisitorUpdate != null) {
                        val gotKnownNow = sum.analyzed && sum.knownFaceCount > 0 && !sum.primaryKnownName.isNullOrBlank()
                        if (gotKnownNow) {
                            deliveredInitialVisitorFrame.set(true)
                            deliveredKnownVisitor.set(true)
                            val prevName = lastEmittedKnownNameRef.get()
                            val prevScore = lastEmittedKnownScoreRef.get()
                            val curName = sum.primaryKnownName
                            val curScore = sum.primaryKnownScorePct
                            val shouldEmitKnown = prevName == null ||
                                prevName != curName ||
                                (curScore >= prevScore + 5)
                            if (shouldEmitKnown) {
                                lastEmittedKnownNameRef.set(curName)
                                lastEmittedKnownScoreRef.set(curScore)
                                runCatching {
                                    onLiveVisitorUpdate.invoke(
                                        jpegBytes,
                                        curName,
                                        sum.primaryKnownRole,
                                        curScore.takeIf { it > 0 },
                                        true
                                    )
                                }
                            }
                        } else if (deliveredInitialVisitorFrame.compareAndSet(false, true)) {
                            runCatching {
                                onLiveVisitorUpdate.invoke(jpegBytes, null, null, null, false)
                            }
                        }
                    }
                    if (!sum.analyzed) return@NativeHeadlessWebRtcClient
                    if (sum.motionInRoi) motionDetectedFlag.set(true)
                    if (sum.knownFaceCount > 0) {
                        knownConfirmedFrames.incrementAndGet()
                        sum.primaryKnownName?.let { knownPersonNameRef.set(it) }
                        sum.primaryKnownRole?.let { knownPersonRoleRef.set(it) }
                        if (sum.primaryKnownScorePct > knownPersonScoreRef.get()) {
                            knownPersonScoreRef.set(sum.primaryKnownScorePct)
                        }
                        if (sum.primaryKnownSharpness > bestKnownSharpnessRef.get()) {
                            bestKnownSharpnessRef.set(sum.primaryKnownSharpness)
                        }
                    }
                    if (sum.unknownConfirmed) unknownConfirmedFlag.set(true)
                    if (sum.suspiciousActive) suspiciousActiveFlag.set(true)
                    if (sum.isNightIr) nightIrObserved.set(true)
                    if (sum.vehicleCandidate) {
                        if (vehicleStreak.incrementAndGet() >= 2) {
                            vehicleConfirmedFlag.set(true)
                        }
                    } else {
                        vehicleStreak.set(0)
                    }
                    if (sum.personCandidate) {
                        val blobs = sum.personBlobCount.coerceAtLeast(1)
                        while (true) {
                            val curMax = maxPersonCount.get()
                            if (blobs <= curMax || maxPersonCount.compareAndSet(curMax, blobs)) break
                        }
                        val ps = personStreak.incrementAndGet()
                        // Require 2 consecutive upright person silhouette frames (~0.5–1.0s) so 1-frame AGC/IR glitches never false-alarm!
                        if (ps >= 2) {
                            personConfirmedFlag.set(true)
                        }
                    } else {
                        personStreak.set(0)
                    }
                },
                onRemoteDisconnected = { _ ->
                    remoteClosed.set(true)
                    firstFrameLatch.countDown()
                }
            )
            activeClientRef.set(client)

            // Connect Native WebRTC over Tuya MQTT TLS
            client.startSync()
            if (!manualTest && !fastDoorbellCallCapture && trigger == BurstTriggerKind.MOTION && isCellularNow && !preemptRequested.get()) {
                recordCellularMotionBurst(startedAtMs)
            }

            // Wait up to 12s for first decoded frame (interruptible on preempt/disconnect)
            val gotFirst = firstFrameLatch.await(HeadlessBurstPolicy.CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!gotFirst || remoteClosed.get() || preemptRequested.get()) {
                finalAction = if (preemptRequested.get()) {
                    HeadlessBurstAction.STOP_PREEMPTED
                } else {
                    HeadlessBurstAction.STOP_NORMAL_TIMEOUT
                }
                val stage = client.diagnosticStage()
                val rawFrames = client.rawSinkFramesCount()
                outcomeLabel = when {
                    preemptRequested.get() -> "أُوقِف لصالح البث المباشر"
                    remoteClosed.get() -> "أغلقت الكاميرا الجلسة ($stage)"
                    else -> "تعذر استلام إطار ($stage • خام=$rawFrames)"
                }
            } else {
                // Active AI inspection loop: 3-6s early exit for known face, 5-8s normal, up to 20s for unknown/suspicious
                while (!remoteClosed.get() && !Thread.currentThread().isInterrupted) {
                    val nowLoop = System.currentTimeMillis()
                    val firstTs = firstFrameAtMs.get().takeIf { it > 0L } ?: startedAtMs
                    val elapsedAfterFirst = nowLoop - firstTs
                    // Fast doorbell-call visitor capture: grab clear frame + face check in 2–4.5s (even on dark frames!) and release camera (protocol:302) immediately!
                    if (fastDoorbellCallCapture && !preemptRequested.get()) {
                        val gotKnownFast = deliveredKnownVisitor.get() && elapsedAfterFirst >= 1_500L
                        val gotClearWindow = deliveredInitialVisitorFrame.get() && elapsedAfterFirst >= 3_800L
                        val hardFastCap = elapsedAfterFirst >= 4_500L
                        if (gotKnownFast || gotClearWindow || hardFastCap) {
                            finalAction = if (gotKnownFast) {
                                HeadlessBurstAction.STOP_KNOWN_CONFIRMED
                            } else {
                                HeadlessBurstAction.STOP_NORMAL_TIMEOUT
                            }
                            break
                        }
                    }
                    val decision = HeadlessBurstPolicy.evaluateWindow(
                        elapsedSinceBurstStartMs = nowLoop - startedAtMs,
                        elapsedSinceFirstFrameMs = nowLoop - firstTs,
                        preemptRequested = preemptRequested.get() || foregroundLiveActive.get(),
                        knownConfirmedFrames = knownConfirmedFrames.get(),
                        bestKnownSharpness = bestKnownSharpnessRef.get(),
                        unknownConfirmed = unknownConfirmedFlag.get(),
                        suspiciousActive = suspiciousActiveFlag.get(),
                        nightWatchActive = nightWatchActive,
                        isCellular = isCellularNow
                    )
                    if (decision != HeadlessBurstAction.CONTINUE) {
                        finalAction = decision
                        break
                    }
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                        finalAction = HeadlessBurstAction.STOP_PREEMPTED
                        break
                    }
                }
            }

            // Post-window non-face alert handling (People + Vehicles filter vs Shadow suppression!)
            val hadAnyFace = knownConfirmedFrames.get() > 0 || unknownConfirmedFlag.get()
            val hadSuspicious = suspiciousActiveFlag.get()
            val bestJpeg = bestFrameJpegRef.get()
            var alertDispatched = hadAnyFace || hadSuspicious

            if (!hadAnyFace && !hadSuspicious && !preemptRequested.get()) {
                if (trigger == BurstTriggerKind.DOORBELL && bestJpeg != null && doorbellNotifId != null) {
                    val (_, snapUrl) = LocalMediaStore.saveSnapshotBytes(appCtx, bestJpeg, "doorbell")
                    SmartNotificationCenter.dispatch(
                        ctx = appCtx,
                        payload = NotificationEventPayload(
                            kind = "doorbell_ring",
                            severity = "critical",
                            title = "رنين جرس الباب الآن",
                            details = "تم التقاط لقطة مباشرة من الباب — اضغط للمعاينة أو فتح الباب",
                            snapshotUrl = snapUrl,
                            inlineJpegBytes = bestJpeg,
                            replaceNotificationId = doorbellNotifId,
                            silentUpdate = true
                        ),
                        cfgOverride = cfg,
                        bypassCooldown = true
                    )
                    outcomeLabel = "تم توثيق لقطة الجرس"
                } else if (trigger == BurstTriggerKind.MOTION) {
                    val nonFaceDecision = HeadlessBurstPolicy.decideNonFaceNotification(
                        peopleVehiclesOnly = cfg.backgroundHeadlessPeopleVehiclesOnly,
                        vehicleConfirmed = vehicleConfirmedFlag.get(),
                        motionDetected = motionDetectedFlag.get(),
                        personConfirmed = personConfirmedFlag.get(),
                        hasCameraFrame = bestJpeg != null
                    )
                    when (nonFaceDecision) {
                        NonFaceAlertDecision.ALERT_PERSON -> {
                            alertDispatched = true
                            val (pTitle, pDetails) = NightIrVisionPolicy.formatPersonAlertTitleAndDetails(
                                personCount = maxPersonCount.get().coerceAtLeast(1),
                                isNight = nightWatchActive || nightIrObserved.get()
                            )
                            val snapUrl = bestJpeg?.let { LocalMediaStore.saveSnapshotBytes(appCtx, it, "person").second }
                            val severity = if (nightWatchActive) "critical" else "warning"
                            val pushRes = LocalMediaStore.pushEventDetailed(
                                appCtx, "person_detected", severity,
                                pTitle,
                                pDetails,
                                snapshotUrl = snapUrl
                            )
                            if (!pushRes.suppressed) {
                                SmartNotificationCenter.dispatch(
                                    ctx = appCtx,
                                    payload = NotificationEventPayload(
                                        kind = "person_detected",
                                        severity = severity,
                                        title = pTitle,
                                        details = pDetails,
                                        snapshotUrl = snapUrl,
                                        inlineJpegBytes = bestJpeg
                                    ),
                                    cfgOverride = cfg
                                )
                            }
                            outcomeLabel = pTitle
                        }
                        NonFaceAlertDecision.ALERT_VEHICLE -> {
                            alertDispatched = true
                            val snapUrl = bestJpeg?.let { LocalMediaStore.saveSnapshotBytes(appCtx, it, "vehicle").second }
                            val pushRes = LocalMediaStore.pushEventDetailed(
                                appCtx, "vehicle", "info",
                                "مركبة أمام الباب",
                                "مركبة قرب الباب",
                                snapshotUrl = snapUrl
                            )
                            if (!pushRes.suppressed) {
                                SmartNotificationCenter.dispatch(
                                    ctx = appCtx,
                                    payload = NotificationEventPayload(
                                        kind = "vehicle",
                                        severity = "info",
                                        title = "مركبة أمام الباب",
                                        details = "تم رصد حركة سيارة أو مركبة قرب الباب",
                                        snapshotUrl = snapUrl,
                                        inlineJpegBytes = bestJpeg
                                    ),
                                    cfgOverride = cfg
                                )
                            }
                            outcomeLabel = "تم رصد مركبة"
                        }
                        NonFaceAlertDecision.ALERT_MOTION -> {
                            alertDispatched = true
                            val snapUrl = bestJpeg?.let { LocalMediaStore.saveSnapshotBytes(appCtx, it, "motion").second }
                            val pushRes = LocalMediaStore.pushEventDetailed(
                                appCtx, "motion", "info",
                                "حركة أمام الباب",
                                "حركة قرب الباب",
                                snapshotUrl = snapUrl
                            )
                            if (!pushRes.suppressed) {
                                SmartNotificationCenter.dispatch(
                                    ctx = appCtx,
                                    payload = NotificationEventPayload(
                                        kind = "motion",
                                        severity = "info",
                                        title = "حركة أمام الباب",
                                        details = "حركة قرب الباب",
                                        snapshotUrl = snapUrl,
                                        inlineJpegBytes = bestJpeg
                                    ),
                                    cfgOverride = cfg
                                )
                            }
                            outcomeLabel = "تم توثيق حركة"
                        }
                        NonFaceAlertDecision.SILENT_LOG_ONLY -> {
                            if (!manualTest && !suppressSilentMotionLog && cfg.saveSilentShadowEvents) {
                                // Optional silent shadow logging (disabled by default to prevent shadow JPEG & card spam!)
                                val snapUrl = bestJpeg?.let { LocalMediaStore.saveSnapshotBytes(appCtx, it, "motion").second }
                                LocalMediaStore.pushEvent(
                                    appCtx, "motion", "info",
                                    "حركة خفيفة / ظل أمام الباب",
                                    "حركة خفيفة بدون إشعار",
                                    snapshotUrl = snapUrl
                                )
                                outcomeLabel = "حركة ظل — حُفظت بصمت"
                            } else {
                                outcomeLabel = when {
                                    suppressSilentMotionLog -> "اللقطة الفورية محفوظة"
                                    !manualTest -> "حركة ظل — تم تجاهلها لتوفير المساحة"
                                    else -> "تم الفحص"
                                }
                            }
                        }
                    }
                }
            }
            val decodedTotal = client.decodedFramesCount()
            if (knownPersonNameRef.get() != null) {
                outcomeLabel = "تم التعرف على ${knownPersonNameRef.get()} ($decodedTotal إطار)"
            } else if (unknownConfirmedFlag.get()) {
                outcomeLabel = "تم رصد شخص مجهول ($decodedTotal إطار)"
            } else if (hadSuspicious) {
                outcomeLabel = "تم رصد نشاط مشبوه ($decodedTotal إطار)"
            } else if (decodedTotal > 0 && outcomeLabel == "تم الفحص") {
                outcomeLabel = "لا يوجد وجه واضح أمام الباب ($decodedTotal إطار)"
            }

            // On manual diagnostic test, ALWAYS send a photo notification with exact frame count & captured frame
            // whenever a face/suspicious notification wasn't already fired, so user gets immediate proof!
            if (manualTest && !hadAnyFace && !hadSuspicious && !preemptRequested.get()) {
                val testSnapUrl = bestJpeg?.let {
                    runCatching { LocalMediaStore.saveSnapshotBytes(appCtx, it, "bgtest").second }.getOrNull()
                }
                val diagDetail = if (decodedTotal > 0) {
                    "التقطت الكاميرا $decodedTotal إطار بنجاح وأُغلقت فوراً — لم يُرصد وجه واضح في الكادر"
                } else {
                    "لم يصل إطار فيديو (${client.diagnosticStage()})"
                }
                SmartNotificationCenter.dispatch(
                    ctx = appCtx,
                    payload = NotificationEventPayload(
                        kind = "test_preview",
                        severity = "info",
                        title = "نتيجة الفحص الخلفي الصامت",
                        details = diagDetail,
                        snapshotUrl = testSnapUrl,
                        inlineJpegBytes = bestJpeg
                    ),
                    cfgOverride = cfg,
                    bypassCooldown = true
                )
            }

            val durMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
            return BurstOutcome(
                executed = true,
                skipReason = BurstSkipReason.NONE,
                stopAction = finalAction,
                detectedFace = hadAnyFace,
                detectedKnownName = knownPersonNameRef.get(),
                detectedVehicle = vehicleConfirmedFlag.get(),
                alertDispatched = alertDispatched,
                capturedPhotoJpeg = bestJpeg,
                durationMs = durMs,
                framesDecoded = decodedTotal,
                summaryLabel = outcomeLabel
            )
        } catch (e: Exception) {
            val safeErr = LogRedactionPolicy.redact(e.message, maxLen = 120)
            Log.w(TAG, "Headless burst ended with warning: $safeErr")
            val errShort = safeErr.trim().take(50)
            outcomeLabel = if (errShort.isNotEmpty()) "تعذر الفحص: $errShort" else "تعذر إكمال الفحص الخلفي"
            return BurstOutcome(
                executed = true,
                skipReason = BurstSkipReason.NONE,
                stopAction = HeadlessBurstAction.STOP_NORMAL_TIMEOUT,
                durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
                framesDecoded = client?.decodedFramesCount() ?: 0,
                summaryLabel = outcomeLabel
            )
        } finally {
            runCatching { watchdogFuture?.cancel(false) }
            OnDeviceVisionEngine.setHeadlessBurstContext(false, null, false)
            runCatching { OnDeviceVisionEngine.onStreamStopped() }

            // Mandatory explicit protocol:302 disconnect + full libwebrtc native teardown!
            runCatching { client?.close() }
            activeClientRef.set(null)

            runCatching {
                if (wakeLock?.isHeld == true) wakeLock.release()
            }

            val endTs = System.currentTimeMillis()
            val totalDur = (endTs - startedAtMs).coerceAtLeast(0L)
            lastBurstEndMs.set(endTs)
            burstRunning.set(false)
            doneLatch.countDown()
            burstDoneLatchRef.compareAndSet(doneLatch, null)

            onServiceBannerChanged(null)
            _status.update {
                it.copy(
                    active = false,
                    activeTrigger = null,
                    lastBurstAtMs = endTs,
                    lastSkipReason = BurstSkipReason.NONE,
                    lastOutcomeLabel = "خامل • 0 جلسات نشطة • آخر فحص: $outcomeLabel (${totalDur / 1000L}ث)",
                    totalBurstsToday = todayBurstCount.get(),
                    lastDurationMs = totalDur
                )
            }
            scheduleIdleOnnxRelease()
        }
    }

    private fun incrementTodayBurstCount() {
        val doy = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
        if (todayDayOfYear.getAndSet(doy) != doy) {
            todayBurstCount.set(1)
        } else {
            todayBurstCount.incrementAndGet()
        }
    }

    private fun cancelIdleOnnxRelease() {
        idleReleaseFuture.getAndSet(null)?.cancel(false)
    }

    private fun scheduleIdleOnnxRelease() {
        cancelIdleOnnxRelease()
        val f = scheduler.schedule({
            if (!burstRunning.get() && !foregroundLiveActive.get() && !TuyaWebRtcMqttManager.hasActiveSession()) {
                Log.d(TAG, "Reclaiming idle ONNX sessions after 60s quiet period")
                runCatching { FaceAiEngine.release() }
            }
        }, HeadlessBurstPolicy.POST_BURST_AI_IDLE_RELEASE_MS, TimeUnit.MILLISECONDS)
        idleReleaseFuture.set(f)
    }

    private fun readBatteryState(ctx: Context): Pair<Int, Boolean> {
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return 100 to false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val pct = if (level >= 0) ((level * 100) / scale).coerceIn(0, 100) else 100
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            pct to charging
        }.getOrDefault(100 to false)
    }

    internal fun isNightWatchActiveNow(ctx: Context): Boolean {
        return runCatching {
            val rules = LocalMediaStore.loadSettings(ctx).optJSONObject("suspicious_rules") ?: return false
            if (!rules.optBoolean("night_watch_enabled", true)) return false
            val start = rules.optString("night_start", "00:00").split(":")
            val end = rules.optString("night_end", "05:30").split(":")
            val startM = start[0].toInt() * 60 + start[1].toInt()
            val endM = end[0].toInt() * 60 + end[1].toInt()
            val cal = Calendar.getInstance()
            val nowM = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            if (startM <= endM) nowM in startM..endM else (nowM >= startM || nowM <= endM)
        }.getOrDefault(false)
    }
}
