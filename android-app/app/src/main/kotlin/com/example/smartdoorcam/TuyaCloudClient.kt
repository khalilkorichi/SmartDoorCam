package com.example.smartdoorcam

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection

data class TuyaTriggerShadow(
    val lastMotionTs: Long,
    val lastDoorbellTs: Long,
    val motionSwitch: Boolean
)

data class TuyaDeviceSummary(
    val id: String,
    val name: String,
    val online: Boolean,
    val productName: String,
    val motionSwitch: Boolean,
    val recordSwitch: Boolean,
    val basicFlip: Boolean,
    val basicOsd: Boolean,
    val sdTotalGb: Double,
    val sdUsedGb: Double,
    val sdFreeGb: Double,
    val lastMotionTs: Long,
    val lastDoorbellTs: Long,
    val supportsBasicPrivate: Boolean = false
)

data class TuyaWebRtcConfig(
    val auth: String,
    val motoId: String,
    val icesJson: JSONArray,
    val supportsWebRtc: Boolean,
    val protocolVersion: String
)

data class TuyaMqttHubConfig(
    val url: String,
    val clientId: String,
    val username: String,
    val password: String,
    val publishTopic: String,
    val subscribeTopic: String
)

/**
 * Pure-Kotlin Tuya OpenAPI v1.0 / v2.0 HTTPS client (direct port of rust-app/src/tuya.rs).
 * Works identically over Wi-Fi AND 4G/5G cellular with zero PC server dependency!
 * Uses standard HTTPS (443), HMAC-SHA256 signing, warm token caching, and 1x retry on cellular handoffs.
 */
object TuyaCloudClient {
    private data class CachedToken(val accessToken: String, val expiresAtMs: Long, val keyFingerprint: String)
    private data class CachedWebRtcConfig(val config: TuyaWebRtcConfig, val expiresAtMs: Long, val cacheKey: String)

    const val QUOTA_EXHAUSTED_MSG_AR = "انتهت الحصة الشهرية لخدمة الكاميرا — جدّدها من لوحة الحساب"
    private const val QUOTA_BACKOFF_MS = 15L * 60L * 1_000L
    private const val WEBRTC_CONFIG_CACHE_TTL_MS = TuyaQuotaEconomyPolicy.WEBRTC_CONFIG_CACHE_TTL_MS

    private val tokenLock = Any()

    @Volatile
    private var cachedToken: CachedToken? = null

    @Volatile
    private var cachedWebRtcConfig: CachedWebRtcConfig? = null

    @Volatile
    private var quotaExhaustedUntilMs: Long = 0L

    @Volatile
    private var quotaExhaustedKeyFp: String = ""

    @Volatile
    private var cachedBasicPrivateSupport: Pair<String, Boolean>? = null

    fun isQuotaOrSubscriptionError(code: Int): Boolean =
        code == 28841004 || code == 28841002 || code == 28841006

    fun isQuotaExhaustedNow(creds: TuyaCredentials? = null, nowMs: Long = System.currentTimeMillis()): Boolean {
        val until = quotaExhaustedUntilMs
        if (until <= nowMs) return false
        if (creds != null && quotaExhaustedKeyFp.isNotEmpty() && quotaExhaustedKeyFp != credsFingerprint(creds)) {
            return false
        }
        return true
    }

    fun clearQuotaBackoff() {
        quotaExhaustedUntilMs = 0L
        quotaExhaustedKeyFp = ""
    }

    fun invalidateWebRtcConfigCache() {
        synchronized(tokenLock) { cachedWebRtcConfig = null }
    }

    private fun recordResponseQuotaState(creds: TuyaCredentials, resp: JSONObject) {
        if (resp.optBoolean("success", false)) {
            if (quotaExhaustedUntilMs > 0L) clearQuotaBackoff()
            return
        }
        val code = resp.optInt("code", 0)
        if (isQuotaOrSubscriptionError(code)) {
            quotaExhaustedKeyFp = credsFingerprint(creds)
            quotaExhaustedUntilMs = System.currentTimeMillis() + QUOTA_BACKOFF_MS
        }
    }

    fun invalidateToken() {
        synchronized(tokenLock) {
            cachedToken = null
            cachedWebRtcConfig = null
        }
        clearQuotaBackoff()
    }

    fun refreshTokenNowSync(creds: TuyaCredentials): Boolean {
        return try {
            invalidateToken()
            getTokenSync(creds).isNotBlank()
        } catch (_: Exception) {
            false
        }
    }

    /** Pure JSON parser verifying whether shadow/properties contains basic_private (DP 105). */
    fun parseBasicPrivateSupport(shadowJson: JSONObject?): Boolean {
        val props = shadowJson?.optJSONObject("result")?.optJSONArray("properties") ?: return false
        val codes = ArrayList<String>(props.length())
        val dpIds = ArrayList<Int>(props.length())
        for (i in 0 until props.length()) {
            val p = props.optJSONObject(i) ?: continue
            codes.add(p.optString("code"))
            dpIds.add(p.optInt("dp_id", -1))
        }
        return SessionLifecyclePolicy.hasBasicPrivateCapability(codes, dpIds)
    }

    /** Checks (with per-device cache) whether the connected Tuya camera supports basic_private (DP 105). */
    fun checkBasicPrivateSupportSync(creds: TuyaCredentials, forceRefresh: Boolean = false): Boolean {
        val devId = creds.deviceId
        if (devId.isBlank()) return false
        if (!forceRefresh) {
            cachedBasicPrivateSupport?.let { (cachedDev, supported) ->
                if (cachedDev == devId) return supported
            }
        }
        val supported = try {
            val shadow = signedRequestSync(creds, "GET", "/v2.0/cloud/thing/$devId/shadow/properties")
            parseBasicPrivateSupport(shadow)
        } catch (_: Exception) {
            false
        }
        cachedBasicPrivateSupport = devId to supported
        return supported
    }

    /**
     * Step 2 of Hardware-Safe Instant Flush:
     * If and ONLY if the device supports basic_private (DP 105), activates privacy mode for ~2.5s
     * then guarantees disabling it (up to 3 retries) to force-drop all external P2P/WebRTC sessions
     * without rebooting the camera hardware or wearing flash storage.
     * Returns Pair(basicPrivateSupported, privacyPulsed).
     */
    fun pulseBasicPrivateSync(creds: TuyaCredentials, holdMs: Long = 2500L): Pair<Boolean, Boolean> {
        val supported = checkBasicPrivateSupportSync(creds, forceRefresh = false)
        if (!supported) return false to false
        val onOk = setDevicePropertySync(creds, "basic_private", true)
        if (!onOk) return true to false
        try {
            try {
                Thread.sleep(holdMs.coerceIn(1500L, 4000L))
            } catch (_: InterruptedException) {}
        } finally {
            // Safety guarantee: retry turning privacy OFF so the camera never stays blinded
            for (attempt in 1..3) {
                if (setDevicePropertySync(creds, "basic_private", false)) break
                try { Thread.sleep(450L) } catch (_: InterruptedException) {}
            }
        }
        return true to true
    }

    private fun sha256HexLower(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun hmacSha256HexUpper(secret: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val raw = mac.doFinal(data.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(raw.size * 2)
        for (b in raw) sb.append(String.format("%02X", b))
        return sb.toString()
    }

    private fun credsFingerprint(c: TuyaCredentials): String =
        "${c.endpoint}|${c.accessId}|${c.accessSecret.hashCode()}"

    private fun rawRequestSync(
        creds: TuyaCredentials,
        method: String,
        path: String,
        body: JSONObject? = null,
        token: String? = null
    ): JSONObject {
        if (!creds.isConfigured()) {
            throw IOException("بيانات ربط الكاميرا غير مكتملة في الإعدادات")
        }

        val bodyStr = body?.toString() ?: ""
        val contentSha = sha256HexLower(bodyStr.toByteArray(Charsets.UTF_8))
        val stringToSign = "$method\n$contentSha\n\n$path"
        val fullUrl = "${creds.endpoint.trim().trimEnd('/')}$path"

        var lastEx: Exception? = null
        // Retry once on transient cellular 4G/5G socket/DNS glitches or Wi-Fi <-> 4G handoff!
        for (attempt in 0..1) {
            val t = System.currentTimeMillis().toString()
            val signPayload = "${creds.accessId}${token ?: ""}$t$stringToSign"
            val sign = hmacSha256HexUpper(creds.accessSecret, signPayload)

            val conn = (URL(fullUrl).openConnection() as HttpsURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 12_000
                useCaches = false
                // Avoid stale keep-alive sockets across Wi-Fi <-> 4G/5G network switches
                setRequestProperty("Connection", "close")
                setRequestProperty("client_id", creds.accessId)
                setRequestProperty("sign", sign)
                setRequestProperty("t", t)
                setRequestProperty("sign_method", "HMAC-SHA256")
                if (!token.isNullOrEmpty()) {
                    setRequestProperty("access_token", token)
                }
                if (body != null && (method == "POST" || method == "PUT")) {
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    doOutput = true
                }
            }

            try {
                if (body != null && (method == "POST" || method == "PUT")) {
                    conn.outputStream.use { it.write(bodyStr.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                TuyaQuotaTracker.recordCall(path)
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
                return JSONObject(text)
            } catch (e: IOException) {
                lastEx = e
                if (attempt == 0) {
                    try { Thread.sleep(250) } catch (_: InterruptedException) {}
                }
            } finally {
                conn.disconnect()
            }
        }
        throw lastEx ?: IOException("تعذر الاتصال بالإنترنت أو بالكاميرا")
    }

    private fun refreshTokenSync(creds: TuyaCredentials): String {
        val resp = rawRequestSync(creds, "GET", "/v1.0/token?grant_type=1", null, null)
        if (!resp.optBoolean("success", false)) {
            throw IOException("تحقق من بيانات ربط الكاميرا في الإعدادات")
        }
        val res = resp.optJSONObject("result") ?: throw IOException("تعذر التحقق من حساب الكاميرا")
        val accessToken = res.optString("access_token", "")
        if (accessToken.isBlank()) throw IOException("تعذر التحقق من حساب الكاميرا")
        val expireSecs = res.optLong("expire_time", 7200L)
        val expiresAt = System.currentTimeMillis() + (expireSecs * 1000L)
        synchronized(tokenLock) {
            cachedToken = CachedToken(accessToken, expiresAt, credsFingerprint(creds))
        }
        return accessToken
    }

    fun getTokenSync(creds: TuyaCredentials): String {
        val fp = credsFingerprint(creds)
        val now = System.currentTimeMillis()
        synchronized(tokenLock) {
            val c = cachedToken
            if (c != null && c.keyFingerprint == fp && now + 120_000L < c.expiresAtMs) {
                return c.accessToken
            }
        }
        return refreshTokenSync(creds)
    }

    fun signedRequestSync(
        creds: TuyaCredentials,
        method: String,
        path: String,
        body: JSONObject? = null
    ): JSONObject {
        val tok = getTokenSync(creds)
        val resp = rawRequestSync(creds, method, path, body, tok)
        if (!resp.optBoolean("success", false) && resp.optInt("code", 0) == 1010) {
            val fresh = refreshTokenSync(creds)
            val retried = rawRequestSync(creds, method, path, body, fresh)
            recordResponseQuotaState(creds, retried)
            return retried
        }
        recordResponseQuotaState(creds, resp)
        return resp
    }

    /**
     * Opens or closes the door directly over Tuya Cloud HTTPS (works on Wi-Fi AND 4G/5G from anywhere!).
     * Uses Thing Model v2.0 shadow/properties/issue with automatic fallback to Tap-to-Run scene.
     */
    fun executeDoorActionSync(
        context: Context,
        creds: TuyaCredentials,
        isClose: Boolean
    ): Triple<Boolean, Long, String> {
        val netKind = NetworkStateMonitor.currentKind(context)
        if (netKind == NetworkKind.NONE) {
            return Triple(false, 0L, "لا يوجد اتصال بالإنترنت")
        }
        if (!creds.isConfigured()) {
            return Triple(false, 0L, "أكمل بيانات ربط الكاميرا في الإعدادات أولاً")
        }
        if (isClose && !creds.doorCloseEnabled) {
            return Triple(false, 0L, "فعّل زر غلق الباب أولاً من الإعدادات")
        }

        val devId = if (isClose) creds.doorCloseDeviceId.ifBlank { creds.deviceId } else creds.deviceId
        val dpCode = if (isClose) creds.doorCloseDpCode.ifBlank { "accessory_lock2" } else "accessory_lock"
        val t0 = System.currentTimeMillis()

        return try {
            val props = JSONObject().put(dpCode, true)
            val body = JSONObject().put("properties", props)
            val resp = signedRequestSync(
                creds,
                "POST",
                "/v2.0/cloud/thing/$devId/shadow/properties/issue",
                body
            )
            val elapsed = System.currentTimeMillis() - t0
            if (resp.optBoolean("success", false)) {
                val verb = if (isClose) "غلق" else "فتح"
                return Triple(true, elapsed, "تم $verb الباب بنجاح")
            }

            // Fallback to Tap-to-Run scene for Door Open if configured
            if (!isClose && creds.openSceneId.isNotBlank()) {
                val sresp = signedRequestSync(
                    creds,
                    "POST",
                    "/v2.0/cloud/scene/rule/${creds.openSceneId}/actions/trigger",
                    JSONObject()
                )
                val totalMs = System.currentTimeMillis() - t0
                if (sresp.optBoolean("success", false)) {
                    return Triple(true, totalMs, "تم فتح الباب بنجاح")
                }
            }

            if (isQuotaOrSubscriptionError(resp.optInt("code", 0))) {
                return Triple(false, elapsed, QUOTA_EXHAUSTED_MSG_AR)
            }
            Triple(false, elapsed, "تعذر تنفيذ الأمر — حاول مرة أخرى")
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - t0
            Triple(false, elapsed, "تعذر الاتصال بالكاميرا — تحقق من الإنترنت")
        }
    }

    suspend fun executeDoorAction(context: Context, creds: TuyaCredentials, isClose: Boolean): Triple<Boolean, Long, String> =
        withContext(Dispatchers.IO) { executeDoorActionSync(context, creds, isClose) }

    fun setDevicePropertySync(creds: TuyaCredentials, code: String, value: Any): Boolean {
        return try {
            val props = JSONObject().put(code, value)
            val resp = signedRequestSync(
                creds,
                "POST",
                "/v2.0/cloud/thing/${creds.deviceId}/shadow/properties/issue",
                JSONObject().put("properties", props)
            )
            resp.optBoolean("success", false)
        } catch (_: Exception) {
            false
        }
    }

    suspend fun setDeviceProperty(creds: TuyaCredentials, code: String, value: Any): Boolean =
        withContext(Dispatchers.IO) { setDevicePropertySync(creds, code, value) }

    /**
     * Soft-reboots the Tuya camera (DP 162: device_restart = true) over Wi-Fi OR 4G/5G.
     * Preserves all Wi-Fi settings, pairings, and SD card recordings (NOT a factory reset).
     */
    fun restartDeviceSync(context: Context, creds: TuyaCredentials): Triple<Boolean, Long, String> {
        val netKind = NetworkStateMonitor.currentKind(context)
        if (netKind == NetworkKind.NONE) {
            return Triple(false, 0L, "لا يوجد اتصال بالإنترنت")
        }
        if (!creds.isConfigured()) {
            return Triple(false, 0L, "أكمل بيانات ربط الكاميرا في الإعدادات أولاً")
        }
        val t0 = System.currentTimeMillis()
        return try {
            val body = JSONObject().put("properties", JSONObject().put("device_restart", true))
            val resp = signedRequestSync(
                creds,
                "POST",
                "/v2.0/cloud/thing/${creds.deviceId}/shadow/properties/issue",
                body
            )
            val elapsed = System.currentTimeMillis() - t0
            if (resp.optBoolean("success", false)) {
                Triple(true, elapsed, "تم إرسال أمر إعادة تشغيل الكاميرا")
            } else if (isQuotaOrSubscriptionError(resp.optInt("code", 0))) {
                Triple(false, elapsed, QUOTA_EXHAUSTED_MSG_AR)
            } else {
                Triple(false, elapsed, "تعذر إعادة تشغيل الكاميرا حالياً")
            }
        } catch (e: Exception) {
            val elapsed = System.currentTimeMillis() - t0
            Triple(false, elapsed, "تعذر الاتصال بالكاميرا — تحقق من الإنترنت")
        }
    }

    private val summaryPool = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "TuyaSummaryIo").apply { isDaemon = true }
    }

    fun getDeviceSummarySync(creds: TuyaCredentials): TuyaDeviceSummary {
        val devId = creds.deviceId
        // Prime OAuth token once so both concurrent Tuya API calls reuse it without racing!
        getTokenSync(creds)
        val fInfo = summaryPool.submit<JSONObject> {
            signedRequestSync(creds, "GET", "/v1.0/devices/$devId")
        }
        val fShadow = summaryPool.submit<JSONObject> {
            signedRequestSync(creds, "GET", "/v2.0/cloud/thing/$devId/shadow/properties")
        }
        val info = fInfo.get()
        val shadow = fShadow.get()
        val infoOk = info.optBoolean("success", false)
        val shadowOk = shadow.optBoolean("success", false)
        if (!infoOk || !shadowOk) {
            val errCode = if (!infoOk) info.optInt("code", 0) else shadow.optInt("code", 0)
            if (isQuotaOrSubscriptionError(errCode)) {
                throw IOException(QUOTA_EXHAUSTED_MSG_AR)
            }
            if (!infoOk) {
                throw IOException("تعذر التحقق من حالة الكاميرا")
            }
        }

        val r = info.optJSONObject("result")
        var motionSwitch = true
        var recordSwitch = true
        var basicFlip = false
        var basicOsd = false
        var sdTotal = 0.0
        var sdUsed = 0.0
        var sdFree = 0.0
        var lastMotionTs = 0L
        var lastDoorbellTs = 0L
        val supportsBasicPrivate = parseBasicPrivateSupport(shadow)
        if (devId.isNotBlank()) cachedBasicPrivateSupport = devId to supportsBasicPrivate

        val props = shadow.optJSONObject("result")?.optJSONArray("properties")
        if (props != null) {
            for (i in 0 until props.length()) {
                val p = props.optJSONObject(i) ?: continue
                val code = p.optString("code")
                val ts = p.optLong("time", 0L)
                when (code) {
                    "motion_switch" -> motionSwitch = p.optBoolean("value", true)
                    "record_switch" -> recordSwitch = p.optBoolean("value", true)
                    "basic_flip" -> basicFlip = p.optBoolean("value", false)
                    "basic_osd" -> basicOsd = p.optBoolean("value", false)
                    "sd_storge" -> {
                        val s = p.optString("value", "")
                        val parts = s.split("|").mapNotNull { it.toDoubleOrNull() }
                        if (parts.size == 3) {
                            sdTotal = Math.round(parts[0] / 1_048_576.0 * 100.0) / 100.0
                            sdUsed = Math.round(parts[1] / 1_048_576.0 * 100.0) / 100.0
                            sdFree = Math.round(parts[2] / 1_048_576.0 * 100.0) / 100.0
                        }
                    }
                    "initiative_message" -> if (ts > lastMotionTs) lastMotionTs = ts
                    "doorbell_active", "doorbell_pic" -> if (ts > lastDoorbellTs) lastDoorbellTs = ts
                }
            }
        }

        return TuyaDeviceSummary(
            id = devId,
            name = r?.optString("name", "Door") ?: "Door",
            online = r?.optBoolean("online", false) ?: false,
            productName = r?.optString("product_name", "Video intercom") ?: "Video intercom",
            motionSwitch = motionSwitch,
            recordSwitch = recordSwitch,
            basicFlip = basicFlip,
            basicOsd = basicOsd,
            sdTotalGb = sdTotal,
            sdUsedGb = sdUsed,
            sdFreeGb = sdFree,
            lastMotionTs = lastMotionTs,
            lastDoorbellTs = lastDoorbellTs,
            supportsBasicPrivate = supportsBasicPrivate
        )
    }

    suspend fun getDeviceSummary(creds: TuyaCredentials): TuyaDeviceSummary =
        withContext(Dispatchers.IO) { getDeviceSummarySync(creds) }

    /**
     * Additive lightweight 1-call shadow trigger poll for background AlertMonitorService (saves 50% Tuya quota).
     * Queries ONLY motion & doorbell trigger timestamps without hitting /v1.0/devices/{id}.
     */
    fun pollTriggerShadowSync(creds: TuyaCredentials): TuyaTriggerShadow {
        val devId = creds.deviceId
        val shadow = signedRequestSync(
            creds,
            "GET",
            "/v2.0/cloud/thing/$devId/shadow/properties?codes=initiative_message,doorbell_pic,doorbell_active,motion_switch"
        )
        var lastMotionTs = 0L
        var lastDoorbellTs = 0L
        var motionSwitch = true
        val props = shadow.optJSONObject("result")?.optJSONArray("properties")
        if (props != null) {
            for (i in 0 until props.length()) {
                val p = props.optJSONObject(i) ?: continue
                val code = p.optString("code")
                val ts = p.optLong("time", 0L)
                when (code) {
                    "motion_switch" -> motionSwitch = p.optBoolean("value", true)
                    "initiative_message" -> if (ts > lastMotionTs) lastMotionTs = ts
                    "doorbell_active", "doorbell_pic" -> if (ts > lastDoorbellTs) lastDoorbellTs = ts
                }
            }
        }
        return TuyaTriggerShadow(
            lastMotionTs = lastMotionTs,
            lastDoorbellTs = lastDoorbellTs,
            motionSwitch = motionSwitch
        )
    }

    fun getWebRtcConfigsSync(creds: TuyaCredentials): TuyaWebRtcConfig {
        val key = "${credsFingerprint(creds)}|${creds.deviceId.trim()}"
        val now = System.currentTimeMillis()
        synchronized(tokenLock) {
            val c = cachedWebRtcConfig
            if (c != null && c.cacheKey == key && now < c.expiresAtMs) {
                return c.config
            }
        }
        val resp = signedRequestSync(creds, "GET", "/v1.0/devices/${creds.deviceId}/webrtc-configs")
        if (!resp.optBoolean("success", false)) {
            val msg = if (isQuotaOrSubscriptionError(resp.optInt("code", 0))) {
                QUOTA_EXHAUSTED_MSG_AR
            } else {
                "تعذر تجهيز اتصال البث المباشر"
            }
            throw IOException(msg)
        }
        val r = resp.optJSONObject("result") ?: JSONObject()
        val p2p = r.optJSONObject("p2p_config")
        val auth = r.optString("auth", "").ifBlank { p2p?.optString("auth", "") ?: "" }
        val motoId = r.optString("moto_id", "").ifBlank { p2p?.optString("moto_id", "") ?: "" }
        val icesRaw = p2p?.opt("ices")
        val icesArr = when (icesRaw) {
            is JSONArray -> icesRaw
            is String -> try { JSONArray(icesRaw) } catch (_: Exception) { JSONArray() }
            else -> JSONArray()
        }
        val parsed = TuyaWebRtcConfig(
            auth = auth,
            motoId = motoId,
            icesJson = icesArr,
            supportsWebRtc = r.optBoolean("supports_webrtc", true),
            protocolVersion = r.optString("protocol_version", "2.2")
        )
        synchronized(tokenLock) {
            cachedWebRtcConfig = CachedWebRtcConfig(parsed, System.currentTimeMillis() + WEBRTC_CONFIG_CACHE_TTL_MS, key)
        }
        return parsed
    }

    fun getMqttHubConfigSync(creds: TuyaCredentials, linkId: String): TuyaMqttHubConfig {
        val body = JSONObject()
            .put("uid", creds.uid)
            .put("link_id", linkId)
            .put("link_type", "mqtt")
            .put("topics", "ipc")
            .put("msg_encrypted_version", "2.0")
        val resp = signedRequestSync(creds, "POST", "/v1.0/open-hub/access/config", body)
        if (!resp.optBoolean("success", false)) {
            val msg = if (isQuotaOrSubscriptionError(resp.optInt("code", 0))) {
                QUOTA_EXHAUSTED_MSG_AR
            } else {
                "تعذر تجهيز قناة الاتصال بالكاميرا"
            }
            throw IOException(msg)
        }
        val r = resp.optJSONObject("result") ?: JSONObject()
        val sink = r.optJSONObject("sink_topic")
        val src = r.optJSONObject("source_topic")
        return TuyaMqttHubConfig(
            url = r.optString("url", ""),
            clientId = r.optString("client_id", ""),
            username = r.optString("username", ""),
            password = r.optString("password", ""),
            publishTopic = sink?.optString("ipc", "") ?: "",
            subscribeTopic = src?.optString("ipc", "") ?: ""
        )
    }
}
