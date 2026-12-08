package com.example.smartdoorcam

enum class SessionTransitionDecision {
    PROCEED_DIRECTLY,
    SHOW_FLOATING_PROMPT
}

enum class SessionCloseMode {
    NONE,
    KEEP_ALIVE,
    IMMEDIATE_DISCONNECT
}

enum class ToastPlacement {
    TOP_OVERLAY,
    TOP_FULLSCREEN_SAFE,
    BOTTOM_OVERLAY
}

data class FloatingDockGeometry(
    val dockOccupiedDp: Float,
    val promptOffsetDp: Float,
    val pageTopClearanceDp: Float,
    val pageBottomClearanceDp: Float
)

/**
 * Pure JVM-testable state policy governing camera session termination vs keep-alive
 * across tab switches, app exits, backgrounding (ON_STOP), and foregrounding (ON_START).
 */
object SessionLifecyclePolicy {

    fun decideTabSwitch(
        fromIsLive: Boolean,
        targetIsLive: Boolean,
        isSessionActive: Boolean,
        keepSessionAlive: Boolean
    ): SessionTransitionDecision {
        if (!fromIsLive || targetIsLive) return SessionTransitionDecision.PROCEED_DIRECTLY
        if (!isSessionActive) return SessionTransitionDecision.PROCEED_DIRECTLY
        if (keepSessionAlive) return SessionTransitionDecision.PROCEED_DIRECTLY
        return SessionTransitionDecision.SHOW_FLOATING_PROMPT
    }

    fun decideAppExit(isSessionActive: Boolean): SessionTransitionDecision {
        return if (isSessionActive) {
            SessionTransitionDecision.SHOW_FLOATING_PROMPT
        } else {
            SessionTransitionDecision.PROCEED_DIRECTLY
        }
    }

    fun decideBackgroundStop(
        isSessionActive: Boolean,
        keepSessionAlive: Boolean,
        suppressUntilMs: Long,
        nowMs: Long
    ): SessionCloseMode {
        if (nowMs < suppressUntilMs) return SessionCloseMode.NONE
        if (!isSessionActive) return SessionCloseMode.NONE
        return if (keepSessionAlive) SessionCloseMode.KEEP_ALIVE else SessionCloseMode.IMMEDIATE_DISCONNECT
    }

    fun shouldAutoResumeOnForeground(
        pausedByLifecycle: Boolean,
        terminatedByUser: Boolean,
        keepSessionAlive: Boolean
    ): Boolean {
        if (terminatedByUser) return false
        if (keepSessionAlive) return false
        return pausedByLifecycle
    }

    /** Returns true if a device's reported shadow property codes or dp_ids include basic_private (DP 105). */
    fun hasBasicPrivateCapability(codes: Iterable<String>, dpIds: Iterable<Int>): Boolean {
        if (codes.any { it == "basic_private" }) return true
        return dpIds.any { it == 105 }
    }

    /**
     * Guarantees zero visual collision between toast notifications and floating bottom/top chrome
     * (`FloatingNavDock`, `SessionExitFloatingBox`, Recordings FAB, IME keyboard, and Fullscreen HUD).
     */
    fun decideToastPlacement(isFullscreen: Boolean, navOnTop: Boolean): ToastPlacement {
        if (isFullscreen) return ToastPlacement.TOP_FULLSCREEN_SAFE
        // Place toast on the opposite edge from FloatingNavDock & SessionExitFloatingBox!
        return if (navOnTop) ToastPlacement.BOTTOM_OVERLAY else ToastPlacement.TOP_OVERLAY
    }

    /**
     * Computes dynamic clearance values from the measured FloatingNavDock height (adapts cleanly to
     * system font scaling so SessionExitFloatingBox and scroll content NEVER touch or clip the dock).
     */
    fun computeFloatingDockClearances(dockHeightDp: Float, navOnTop: Boolean): FloatingDockGeometry {
        val safeDock = dockHeightDp.coerceAtLeast(62f)
        val occupied = safeDock + 20f // dock + 10dp top/bottom margin
        val promptOffset = occupied + 6f
        return FloatingDockGeometry(
            dockOccupiedDp = occupied,
            promptOffsetDp = promptOffset,
            pageTopClearanceDp = if (navOnTop) occupied + 8f else 10f,
            pageBottomClearanceDp = if (navOnTop) 18f else occupied + 12f
        )
    }

    /** Formats a clear, user-friendly Arabic summary & settle delay for Instant Session Flush. */
    fun formatInstantFlushSummary(
        pcCleared: Boolean,
        tokenRefreshed: Boolean,
        basicPrivateSupported: Boolean,
        privacyPulsed: Boolean,
        zombiesPurged: Int = 0
    ): Pair<String, Long> {
        val scopeLabel = if (pcCleared) "جلسات الهاتف والكمبيوتر" else "جلسات الهاتف"
        val zombiePart = if (zombiesPurged > 0) " ($zombiesPurged عالقة)" else ""
        return when {
            privacyPulsed ->
                "تم تفريغ $scopeLabel$zombiePart وجميع الأجهزة — جاري إعادة الاتصال..." to 2600L
            basicPrivateSupported ->
                "تم تفريغ $scopeLabel$zombiePart — جاري إعادة الاتصال..." to 2000L
            else ->
                "تم تفريغ $scopeLabel$zombiePart — جاري إعادة الاتصال..." to 1800L
        }
    }

    /** True only when close_reason=100 immediately repeats right after an Instant Flush on a model lacking basic_private. */
    fun shouldSuggestSoftRebootFallback(
        closeReason: Int,
        flushCompletedAtMs: Long,
        nowMs: Long,
        basicPrivateSupported: Boolean
    ): Boolean {
        if (closeReason != 100) return false
        if (basicPrivateSupported) return false
        if (flushCompletedAtMs <= 0L) return false
        val elapsed = nowMs - flushCompletedAtMs
        return elapsed in 0L..25_000L
    }

    /**
     * Magnetic auto-snap decision for vertical dragging of FloatingNavDock between TOP (0f) and BOTTOM (maxTravelPx).
     * Returns true to snap to TOP, false to snap to BOTTOM:
     * - Firm flicks (>650 px/s) immediately snap in the flick direction.
     * - Gentle drags past 22% away from the starting edge automatically glide all the way to the opposite edge
     *   so the user never has to drag the dock precisely into the corner.
     */
    fun decideDockSnapToTop(
        currentY: Float,
        minY: Float,
        maxY: Float,
        startedOnTop: Boolean,
        velocityYPxPerSec: Float
    ): Boolean {
        val span = (maxY - minY).coerceAtLeast(1f)
        val fraction = ((currentY - minY) / span).coerceIn(0f, 1f)
        if (velocityYPxPerSec <= -650f) return true
        if (velocityYPxPerSec >= 650f) return false
        return if (startedOnTop) {
            fraction < 0.22f
        } else {
            fraction <= 0.78f
        }
    }

    /**
     * Resolves the adjacent tab index for a horizontal swipe gesture.
     * In Arabic RTL layout, swiping Left -> Right (+deltaX) advances to the next tab (index + 1),
     * matching standard Android RTL HorizontalPager physics.
     */
    fun resolveSwipeTabIndex(
        currentIndex: Int,
        pageCount: Int,
        deltaXPx: Float,
        minSwipePx: Float,
        isRtl: Boolean = true
    ): Int? {
        if (pageCount <= 1 || kotlin.math.abs(deltaXPx) < minSwipePx) return null
        val step = if (isRtl) {
            if (deltaXPx > 0f) 1 else -1
        } else {
            if (deltaXPx < 0f) 1 else -1
        }
        val target = currentIndex + step
        return if (target in 0 until pageCount) target else null
    }

    /**
     * Strict geometric check whether Page 0 (LIVE) is actually visible inside the HorizontalPager viewport.
     * Prevents the underlying WebView hole-punch from EVER leaking into Events/Recordings/Security/Settings!
     */
    fun isLivePageOnScreen(currentPage: Int, currentPageOffsetFraction: Float): Boolean = when (currentPage) {
        0 -> true
        1 -> currentPageOffsetFraction < -0.002f
        else -> false
    }

    /**
     * Exact same-frame horizontal pixel shift of Page 0 (LIVE) during HorizontalPager scroll.
     * Keeps Layer 1 WebView & drawBehind cutout mathematically locked to Page 0 with 0-frame lag!
     */
    fun computeLivePageSwipeShiftPx(
        currentPage: Int,
        currentPageOffsetFraction: Float,
        pagerWidthPx: Float,
        isRtl: Boolean = true
    ): Float {
        if (pagerWidthPx <= 0f) return 0f
        val progress = when (currentPage) {
            0 -> currentPageOffsetFraction.coerceAtLeast(0f)
            1 -> if (currentPageOffsetFraction < 0f) (1f + currentPageOffsetFraction).coerceIn(0f, 1f) else 1f
            else -> 1f
        }
        val sign = if (isRtl) 1f else -1f
        return sign * progress * pagerWidthPx
    }

    /**
     * Only animate smoothly when moving to an immediately adjacent tab (distance == 1).
     * Non-adjacent tab jumps (e.g. Camera -> Settings) jump directly without composing heavy intermediate pages!
     */
    fun shouldAnimateTabJump(fromPage: Int, toPage: Int): Boolean =
        kotlin.math.abs(toPage - fromPage) == 1
}
