package com.example.smartdoorcam

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class TuyaApiCategory {
    TOKEN,
    HEALTH,
    SNAPSHOT,
    LOGS,
    WEBRTC,
    DOOR,
    SHADOW_POLL,
    OTHER
}

enum class QuotaEconomyTier(val labelAr: String, val summaryAr: String) {
    NORMAL(
        labelAr = "توفير نشط",
        summaryAr = "الاستهلاك منخفض وآمن طوال الشهر"
    ),
    SAVER(
        labelAr = "توفير متقدم",
        summaryAr = "تم تقليل فحوصات الحركة تلقائياً لحماية الحصة"
    ),
    STRICT_RESERVE(
        labelAr = "حماية الحصة",
        summaryAr = "الأولوية للجرس والبث المباشر وفتح الباب فقط"
    )
}

@Immutable
data class TuyaQuotaUsageSnapshot(
    val dayKey: String = "",
    val monthKey: String = "",
    val todayCount: Int = 0,
    val monthCount: Int = 0,
    val dailySoftBudget: Int = TuyaQuotaEconomyPolicy.DAILY_SOFT_BUDGET,
    val monthlySoftBudget: Int = TuyaQuotaEconomyPolicy.MONTHLY_SOFT_BUDGET,
    val tier: QuotaEconomyTier = QuotaEconomyTier.NORMAL,
    val tokenCount: Int = 0,
    val healthCount: Int = 0,
    val snapshotCount: Int = 0,
    val logsCount: Int = 0,
    val webrtcCount: Int = 0,
    val doorCount: Int = 0,
    val pollCount: Int = 0
) {
    val monthPercent: Int
        get() = ((monthCount * 100L) / monthlySoftBudget.coerceAtLeast(1)).toInt().coerceIn(0, 100)
}

/**
 * Pure JVM-testable Tuya Monthly Quota Economy Policy (zero Android framework dependencies).
 *
 * Designed specifically around Tuya IoT Core Trial's 26,000 calls/month (~$0.20 / $3.71 per 1M foreign calls)
 * cap so a 3-phone family setup consumes ~1,800–3,600 calls/month (~7–14% of budget) and automatically
 * throttles non-essential background work before quota can ever run dry mid-month.
 */
object TuyaQuotaEconomyPolicy {
    const val MONTHLY_SOFT_BUDGET = 24_000
    const val DAILY_SOFT_BUDGET = 750

    const val SAVER_DAILY_THRESHOLD = 450
    const val SAVER_MONTHLY_THRESHOLD = 14_000
    const val STRICT_DAILY_THRESHOLD = 650
    const val STRICT_MONTHLY_THRESHOLD = 19_500

    const val NORMAL_MOTION_SNAPSHOT_COOLDOWN_MS = 30_000L
    const val SAVER_MOTION_SNAPSHOT_COOLDOWN_MS = 90_000L

    const val OFFLINE_RECONNECT_MIN_GAP_MS = 45_000L
    const val RECONNECT_BACKFILL_MIN_DEBOUNCE_MS = 60_000L
    const val IDLE_BACKFILL_FALLBACK_INTERVAL_MS = 3L * 60L * 60L * 1_000L
    const val STRICT_RECONNECT_MIN_OFFLINE_MS = 5L * 60L * 1_000L

    const val DIRECT_HEALTH_CACHE_TTL_MS = 5L * 60L * 1_000L
    const val WEBRTC_CONFIG_CACHE_TTL_MS = 5L * 60L * 1_000L
    const val PRIMARY_PULSAR_HEARTBEAT_INTERVAL_MS = 20L * 60L * 1_000L

    fun classifyApiPath(path: String): TuyaApiCategory {
        val p = path.trim().lowercase(Locale.ROOT)
        return when {
            p.startsWith("/v1.0/token") -> TuyaApiCategory.TOKEN
            p.contains("/webrtc-configs") || p.contains("/open-hub/access/config") -> TuyaApiCategory.WEBRTC
            p.contains("/shadow/properties/issue") || p.contains("/scene/rule/") -> TuyaApiCategory.DOOR
            p.contains("/movement-configs") || p.contains("/actions/capture") -> TuyaApiCategory.SNAPSHOT
            p.contains("/logs") || p.contains("/report-logs") -> TuyaApiCategory.LOGS
            p.contains("/shadow/properties?codes=") -> TuyaApiCategory.SHADOW_POLL
            p.startsWith("/v1.0/devices/") || p.contains("/shadow/properties") -> TuyaApiCategory.HEALTH
            else -> TuyaApiCategory.OTHER
        }
    }

    fun evaluateTier(todayCount: Int, monthCount: Int): QuotaEconomyTier {
        val d = todayCount.coerceAtLeast(0)
        val m = monthCount.coerceAtLeast(0)
        return when {
            d >= STRICT_DAILY_THRESHOLD || m >= STRICT_MONTHLY_THRESHOLD -> QuotaEconomyTier.STRICT_RESERVE
            d >= SAVER_DAILY_THRESHOLD || m >= SAVER_MONTHLY_THRESHOLD -> QuotaEconomyTier.SAVER
            else -> QuotaEconomyTier.NORMAL
        }
    }

    /**
     * Critical user-facing operations (Door Open/Close, Live WebRTC, Doorbell snapshots, OAuth Token,
     * and explicit manual refreshes) are ALWAYS permitted. Non-essential background calls throttle
     * cleanly under SAVER and STRICT_RESERVE tiers to protect the rest of the month.
     */
    fun shouldAllowApiCall(
        category: TuyaApiCategory,
        tier: QuotaEconomyTier,
        isUserInitiated: Boolean = false,
        isDoorbellPriority: Boolean = false
    ): Boolean {
        if (isUserInitiated || isDoorbellPriority) return true
        return when (category) {
            TuyaApiCategory.TOKEN,
            TuyaApiCategory.DOOR,
            TuyaApiCategory.WEBRTC -> true
            TuyaApiCategory.SHADOW_POLL -> tier == QuotaEconomyTier.NORMAL
            TuyaApiCategory.HEALTH -> tier == QuotaEconomyTier.NORMAL
            TuyaApiCategory.SNAPSHOT -> tier != QuotaEconomyTier.STRICT_RESERVE
            TuyaApiCategory.LOGS -> tier != QuotaEconomyTier.STRICT_RESERVE
            TuyaApiCategory.OTHER -> tier != QuotaEconomyTier.STRICT_RESERVE
        }
    }

    fun effectiveMotionSnapshotCooldownMs(tier: QuotaEconomyTier): Long = when (tier) {
        QuotaEconomyTier.NORMAL -> NORMAL_MOTION_SNAPSHOT_COOLDOWN_MS
        QuotaEconomyTier.SAVER -> SAVER_MOTION_SNAPSHOT_COOLDOWN_MS
        QuotaEconomyTier.STRICT_RESERVE -> Long.MAX_VALUE
    }

    /**
     * Smart Reconnect-Only Cloud Backfill Gate:
     * - When Pulsar WSS has stayed CONNECTED with zero offline gap, returns `false` (0 wasted hourly log calls!).
     * - When the phone genuinely reconnected after `>= 45s` offline, allows 1 catch-up call (debounced 60s)
     *   so missed doorbell rings & visitors are captured promptly.
     * - When Pulsar is NOT connected, allows periodic fallback at most once every 3 hours (`NORMAL`/`SAVER`).
     */
    fun shouldRunAutoCloudBackfill(
        offlineDurationMs: Long,
        pulsarConnected: Boolean,
        nowMs: Long,
        lastBackfillMs: Long,
        tier: QuotaEconomyTier
    ): Boolean {
        val elapsedSinceLast = if (lastBackfillMs > 0L) (nowMs - lastBackfillMs).coerceAtLeast(0L) else Long.MAX_VALUE
        if (offlineDurationMs >= OFFLINE_RECONNECT_MIN_GAP_MS) {
            if (tier == QuotaEconomyTier.STRICT_RESERVE && offlineDurationMs < STRICT_RECONNECT_MIN_OFFLINE_MS) {
                return false
            }
            return elapsedSinceLast >= RECONNECT_BACKFILL_MIN_DEBOUNCE_MS
        }
        if (pulsarConnected) return false
        if (tier == QuotaEconomyTier.STRICT_RESERVE) return false
        return elapsedSinceLast >= IDLE_BACKFILL_FALLBACK_INTERVAL_MS
    }

    /**
     * Determines whether a `FAMILY_MEMBER` phone should check the zero-Tuya-cost E2EE relay photo
     * (`SDCP1:` in Worker RAM) BEFORE touching Tuya's direct `movement-configs` HTTPS API.
     * Returns `true` for PRIMARY-relayed wakes so 2–3 family phones never multiply Tuya snapshot calls!
     */
    fun shouldPreferFreeRelayPhotoFirst(
        role: DeviceRole,
        fcmEnabled: Boolean,
        hasRelayUrl: Boolean,
        eventId: String
    ): Boolean {
        if (role != DeviceRole.FAMILY_MEMBER) return false
        if (!fcmEnabled || !hasRelayUrl) return false
        // Cloudflare cron wakes (`cf_*`) ran because PRIMARY was offline -> direct Tuya HTTPS is faster there.
        val cleanId = eventId.trim().lowercase(Locale.ROOT)
        return !cleanId.startsWith("cf_")
    }
}

/**
 * Thread-safe local Tuya API quota ledger persisted across restarts (`sdc_tuya_quota_v1`).
 * Never blocks Main Thread on disk writes and exposes an immutable [StateFlow] for UI display.
 */
object TuyaQuotaTracker {
    private const val PREFS_NAME = "sdc_tuya_quota_v1"
    private const val KEY_DAY = "day_key"
    private const val KEY_MONTH = "month_key"
    private const val KEY_TODAY = "today_count"
    private const val KEY_MONTH_COUNT = "month_count"
    private const val KEY_TOKEN = "m_token"
    private const val KEY_HEALTH = "m_health"
    private const val KEY_SNAPSHOT = "m_snapshot"
    private const val KEY_LOGS = "m_logs"
    private const val KEY_WEBRTC = "m_webrtc"
    private const val KEY_DOOR = "m_door"
    private const val KEY_POLL = "m_poll"

    private val lock = Any()
    @Volatile
    private var appCtx: Context? = null
    @Volatile
    private var hydrated = false

    private val _usage = MutableStateFlow(TuyaQuotaUsageSnapshot())
    val usage: StateFlow<TuyaQuotaUsageSnapshot> = _usage.asStateFlow()

    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        ensureHydratedLockedCheck()
    }

    fun currentTier(nowMs: Long = System.currentTimeMillis()): QuotaEconomyTier {
        ensureHydratedLockedCheck(nowMs)
        val snap = _usage.value
        val curDay = formatDayKey(nowMs)
        val curMonth = formatMonthKey(nowMs)
        val effectiveToday = if (snap.dayKey == curDay) snap.todayCount else 0
        val effectiveMonth = if (snap.monthKey == curMonth) snap.monthCount else 0
        return TuyaQuotaEconomyPolicy.evaluateTier(effectiveToday, effectiveMonth)
    }

    fun recordCall(path: String, nowMs: Long = System.currentTimeMillis()) {
        val cat = TuyaQuotaEconomyPolicy.classifyApiPath(path)
        recordCategory(cat, nowMs)
    }

    fun recordCategory(category: TuyaApiCategory, nowMs: Long = System.currentTimeMillis()) {
        val curDay = formatDayKey(nowMs)
        val curMonth = formatMonthKey(nowMs)
        val nextSnap: TuyaQuotaUsageSnapshot
        synchronized(lock) {
            hydrateLocked(nowMs)
            val prev = _usage.value
            val sameDay = prev.dayKey == curDay
            val sameMonth = prev.monthKey == curMonth
            val nextToday = (if (sameDay) prev.todayCount else 0) + 1
            val nextMonth = (if (sameMonth) prev.monthCount else 0) + 1
            val tok = (if (sameMonth) prev.tokenCount else 0) + if (category == TuyaApiCategory.TOKEN) 1 else 0
            val hlth = (if (sameMonth) prev.healthCount else 0) + if (category == TuyaApiCategory.HEALTH) 1 else 0
            val snap = (if (sameMonth) prev.snapshotCount else 0) + if (category == TuyaApiCategory.SNAPSHOT) 1 else 0
            val logs = (if (sameMonth) prev.logsCount else 0) + if (category == TuyaApiCategory.LOGS) 1 else 0
            val wrtc = (if (sameMonth) prev.webrtcCount else 0) + if (category == TuyaApiCategory.WEBRTC) 1 else 0
            val door = (if (sameMonth) prev.doorCount else 0) + if (category == TuyaApiCategory.DOOR) 1 else 0
            val poll = (if (sameMonth) prev.pollCount else 0) + if (category == TuyaApiCategory.SHADOW_POLL) 1 else 0
            nextSnap = TuyaQuotaUsageSnapshot(
                dayKey = curDay,
                monthKey = curMonth,
                todayCount = nextToday,
                monthCount = nextMonth,
                tier = TuyaQuotaEconomyPolicy.evaluateTier(nextToday, nextMonth),
                tokenCount = tok,
                healthCount = hlth,
                snapshotCount = snap,
                logsCount = logs,
                webrtcCount = wrtc,
                doorCount = door,
                pollCount = poll
            )
            _usage.value = nextSnap
            persistLocked(nextSnap)
        }
    }

    private fun ensureHydratedLockedCheck(nowMs: Long = System.currentTimeMillis()) {
        if (hydrated) return
        synchronized(lock) {
            hydrateLocked(nowMs)
        }
    }

    private fun hydrateLocked(nowMs: Long) {
        if (hydrated) return
        val ctx = appCtx ?: return
        hydrated = true
        runCatching {
            val sp = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val curDay = formatDayKey(nowMs)
            val curMonth = formatMonthKey(nowMs)
            val savedDay = sp.getString(KEY_DAY, "") ?: ""
            val savedMonth = sp.getString(KEY_MONTH, "") ?: ""
            val sameDay = savedDay == curDay
            val sameMonth = savedMonth == curMonth
            val today = if (sameDay) sp.getInt(KEY_TODAY, 0).coerceAtLeast(0) else 0
            val month = if (sameMonth) sp.getInt(KEY_MONTH_COUNT, 0).coerceAtLeast(0) else 0
            _usage.value = TuyaQuotaUsageSnapshot(
                dayKey = curDay,
                monthKey = curMonth,
                todayCount = today,
                monthCount = month,
                tier = TuyaQuotaEconomyPolicy.evaluateTier(today, month),
                tokenCount = if (sameMonth) sp.getInt(KEY_TOKEN, 0).coerceAtLeast(0) else 0,
                healthCount = if (sameMonth) sp.getInt(KEY_HEALTH, 0).coerceAtLeast(0) else 0,
                snapshotCount = if (sameMonth) sp.getInt(KEY_SNAPSHOT, 0).coerceAtLeast(0) else 0,
                logsCount = if (sameMonth) sp.getInt(KEY_LOGS, 0).coerceAtLeast(0) else 0,
                webrtcCount = if (sameMonth) sp.getInt(KEY_WEBRTC, 0).coerceAtLeast(0) else 0,
                doorCount = if (sameMonth) sp.getInt(KEY_DOOR, 0).coerceAtLeast(0) else 0,
                pollCount = if (sameMonth) sp.getInt(KEY_POLL, 0).coerceAtLeast(0) else 0
            )
        }
    }

    private fun persistLocked(s: TuyaQuotaUsageSnapshot) {
        val ctx = appCtx ?: return
        runCatching {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_DAY, s.dayKey)
                .putString(KEY_MONTH, s.monthKey)
                .putInt(KEY_TODAY, s.todayCount)
                .putInt(KEY_MONTH_COUNT, s.monthCount)
                .putInt(KEY_TOKEN, s.tokenCount)
                .putInt(KEY_HEALTH, s.healthCount)
                .putInt(KEY_SNAPSHOT, s.snapshotCount)
                .putInt(KEY_LOGS, s.logsCount)
                .putInt(KEY_WEBRTC, s.webrtcCount)
                .putInt(KEY_DOOR, s.doorCount)
                .putInt(KEY_POLL, s.pollCount)
                .apply()
        }
    }

    private fun formatDayKey(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))

    private fun formatMonthKey(ms: Long): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Date(ms))
}
