package com.example.smartdoorcam

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Zero-Knowledge E2EE HTTP signaling & status client talking exclusively to the user's
 * `cloudflare-fcm-relay` Worker (`/api/camnode/signal`, `/api/camnode/status`, `/api/fcm/wake`).
 * Every SDP, ICE candidate, and status blob is AES-256-GCM encrypted (`SDCSIG1:`) using the
 * shared 32-byte Family E2EE Key before leaving the phone.
 */
object CameraNodeRelayClient {
    private const val CONNECT_TIMEOUT_MS = 7_000
    private const val READ_TIMEOUT_MS = 9_000

    data class DecryptedSignalMessage(
        val seq: Int,
        val json: JSONObject
    )

    private fun resolveTarget(ctx: Context, cfg: ServerConfig): Pair<String, String>? {
        val relayTok = SecureCredentialsStore.loadFcmRelayToken(ctx)
        val (baseUrl, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
        if (baseUrl.isBlank() || ServerConfig.isLoopbackUrl(baseUrl) || authTok.isBlank()) return null
        return baseUrl.trimEnd('/') to authTok
    }

    private fun httpRequest(
        fullUrl: String,
        method: String,
        authToken: String,
        bodyJson: String? = null
    ): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Authorization", "Bearer $authToken")
                setRequestProperty("Accept", "application/json")
                if (bodyJson != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (bodyJson != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(bodyJson) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() }.orEmpty()
            if (code in 200..299 && text.isNotBlank()) JSONObject(text) else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** Posts an AES-256-GCM encrypted signaling envelope (`SDCSIG1:`) to `/api/camnode/signal`. */
    fun postEncryptedSignalSync(
        ctx: Context,
        cfg: ServerConfig,
        sessionId: String,
        fromRole: String, // "viewer" | "camera"
        seq: Int,
        payloadJson: JSONObject
    ): Boolean {
        val (baseUrl, authTok) = resolveTarget(ctx, cfg) ?: return false
        val key = SecureCredentialsStore.loadFcmE2eeSecret(ctx) ?: return false
        return try {
            val wire = CameraNodeCrypto.encryptJson(payloadJson.toString(), key) ?: return false
            val body = JSONObject()
                .put("session_id", sessionId)
                .put("from", fromRole)
                .put("seq", seq)
                .put("sdcsig", wire)
            val res = httpRequest("$baseUrl/api/camnode/signal", "POST", authTok, body.toString())
            res?.optBoolean("ok", false) == true
        } finally {
            key.fill(0)
        }
    }

    /** Polls & decrypts signaling envelopes from the peer (`fromRole` = `"camera"` or `"viewer"`). */
    fun pollEncryptedSignalsSync(
        ctx: Context,
        cfg: ServerConfig,
        sessionId: String,
        fromRole: String,
        sinceSeq: Int
    ): List<DecryptedSignalMessage> {
        val (baseUrl, authTok) = resolveTarget(ctx, cfg) ?: return emptyList()
        val key = SecureCredentialsStore.loadFcmE2eeSecret(ctx) ?: return emptyList()
        return try {
            val encSid = URLEncoder.encode(sessionId, "UTF-8")
            val encFrom = URLEncoder.encode(fromRole, "UTF-8")
            val res = httpRequest(
                "$baseUrl/api/camnode/signal?session_id=$encSid&from=$encFrom&since_seq=$sinceSeq",
                "GET",
                authTok
            ) ?: return emptyList()
            val arr = res.optJSONArray("items") ?: return emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val seq = item.optInt("seq", -1)
                    val wire = item.optString("sdcsig", "")
                    if (seq < 0 || wire.isBlank()) continue
                    val plain = CameraNodeCrypto.decryptJson(wire, key) ?: continue
                    runCatching { JSONObject(plain) }.getOrNull()?.let { j ->
                        add(DecryptedSignalMessage(seq = seq, json = j))
                    }
                }
            }
        } finally {
            key.fill(0)
        }
    }

    /** Checks if a viewer recently posted a fresh stream session request (`mode=pending`), returning `(sessionId, ageMs)`. */
    fun pollPendingStreamSessionSync(
        ctx: Context,
        cfg: ServerConfig
    ): Pair<String, Long>? {
        val (baseUrl, authTok) = resolveTarget(ctx, cfg) ?: return null
        val res = httpRequest("$baseUrl/api/camnode/signal?mode=pending", "GET", authTok) ?: return null
        val pending = res.optJSONObject("pending") ?: return null
        val sid = pending.optString("session_id", "").trim()
        if (sid.isBlank()) return null
        // Prefer Cloudflare server-computed age_ms (100% immune to phone clock skew!)
        val ageMs = if (pending.has("age_ms")) {
            pending.optLong("age_ms", 0L).coerceAtLeast(0L)
        } else {
            0L
        }
        return sid to ageMs
    }

    /** Publishes encrypted Camera Node status heartbeat (`SDCSIG1:`) to `/api/camnode/status`. */
    fun publishEncryptedStatusSync(
        ctx: Context,
        cfg: ServerConfig,
        status: CameraNodeStatusSnapshot
    ): Boolean {
        val (baseUrl, authTok) = resolveTarget(ctx, cfg) ?: return false
        val key = SecureCredentialsStore.loadFcmE2eeSecret(ctx) ?: return false
        return try {
            val plain = JSONObject()
                .put("monitoring", status.monitoring)
                .put("streaming", status.streaming)
                .put("name", status.cameraName)
                .put("battery", status.batteryPct)
                .put("charging", status.charging)
                .put("torch", status.torchOn)
                .put("front", status.frontCamera)
                .put("hd", status.hdQuality)
                .put("motion", status.motionEnabled)
                .put("audio", status.audioEnabled)
                .put("ts", System.currentTimeMillis())
            val wire = CameraNodeCrypto.encryptJson(plain.toString(), key) ?: return false
            val body = JSONObject().put("sdcsig", wire)
            val res = httpRequest("$baseUrl/api/camnode/status", "POST", authTok, body.toString())
            res?.optBoolean("ok", false) == true
        } finally {
            key.fill(0)
        }
    }

    /** Fetches and decrypts the Camera Node's live status heartbeat for family viewers. */
    fun fetchEncryptedStatusSync(
        ctx: Context,
        cfg: ServerConfig
    ): CameraNodeStatusSnapshot {
        val (baseUrl, authTok) = resolveTarget(ctx, cfg) ?: return CameraNodeStatusSnapshot(online = false)
        val key = SecureCredentialsStore.loadFcmE2eeSecret(ctx) ?: return CameraNodeStatusSnapshot(online = false)
        return try {
            val res = httpRequest("$baseUrl/api/camnode/status", "GET", authTok)
                ?: return CameraNodeStatusSnapshot(online = false)
            if (!res.optBoolean("online", false)) return CameraNodeStatusSnapshot(online = false)
            val wire = res.optString("sdcsig", "")
            val updatedAt = res.optLong("updated_at", 0L)
            val plain = CameraNodeCrypto.decryptJson(wire, key) ?: return CameraNodeStatusSnapshot(online = false)
            val j = JSONObject(plain)
            // Prefer server-computed age_ms (100% immune to phone clock skew); KV TTL already guarantees freshness
            val fresh = if (res.has("age_ms")) {
                res.optLong("age_ms", 0L).coerceAtLeast(0L) <= 305_000L
            } else {
                true
            }
            CameraNodeStatusSnapshot(
                online = fresh,
                monitoring = j.optBoolean("monitoring", false),
                streaming = j.optBoolean("streaming", false),
                cameraName = j.optString("name", cfg.roomCameraName).ifBlank { cfg.roomCameraName },
                batteryPct = j.optInt("battery", -1),
                charging = j.optBoolean("charging", false),
                torchOn = j.optBoolean("torch", false),
                frontCamera = j.optBoolean("front", false),
                hdQuality = j.optBoolean("hd", true),
                motionEnabled = j.optBoolean("motion", true),
                audioEnabled = j.optBoolean("audio", true),
                updatedAtMs = updatedAt
            )
        } catch (_: Exception) {
            CameraNodeStatusSnapshot(online = false)
        } finally {
            key.fill(0)
        }
    }

    /** Clears stuck pending signaling state on the relay and wakes the Camera Node to reset its camera slot. */
    fun flushStuckSessionsSync(
        ctx: Context,
        cfg: ServerConfig
    ): Boolean {
        val (baseUrl, authTok) = resolveTarget(ctx, cfg) ?: return false
        val resetRes = httpRequest("$baseUrl/api/camnode/reset", "POST", authTok, "{}")
        val wakeOk = sendZeroKnowledgeWakeSync(
            ctx = ctx,
            cfg = cfg,
            eventKind = FcmWakeEventKind.CAM_RESET,
            eventId = "rst_${System.currentTimeMillis()}"
        )
        return (resetRes?.optBoolean("ok", false) == true) || wakeOk
    }

    /** Sends a Zero-Knowledge `SDCM1:` wake (e.g. `CAM_STREAM` to wake Redmi 8A, or `CAM_ALERT` to alert family). */
    fun sendZeroKnowledgeWakeSync(
        ctx: Context,
        cfg: ServerConfig,
        eventKind: FcmWakeEventKind,
        eventId: String,
        jpegBytes: ByteArray? = null
    ): Boolean {
        val relayTok = SecureCredentialsStore.loadFcmRelayToken(ctx)
        val (baseUrl, authTok) = DoorApiClient.resolveRelayTarget(cfg, relayTok)
        if (baseUrl.isBlank() || ServerConfig.isLoopbackUrl(baseUrl) || authTok.isBlank()) return false
        val key = SecureCredentialsStore.loadFcmE2eeSecret(ctx) ?: return false
        return try {
            val nowMs = System.currentTimeMillis()
            val safeId = eventId.trim().replace(Regex("[^A-Za-z0-9._-]"), "").take(64)
                .ifBlank { "cam_${eventKind.wireValue}_$nowMs" }
            if (jpegBytes != null && safeId.length >= 4) {
                val bounded = FcmFamilyKeyManager.prepareBoundedRelayJpeg(jpegBytes)
                val wireSdcp = bounded?.let { FcmPrivacyEngine.encryptPhotoBlob(it, safeId, key) }
                if (wireSdcp != null) {
                    runCatching {
                        DoorApiClient.uploadEncryptedRelayPhotoSync(
                            cfg = cfg,
                            eventId = safeId,
                            wireSdcp = wireSdcp,
                            relayTokenOverride = relayTok
                        )
                    }
                }
            }
            val wire = FcmPrivacyEngine.encryptWakePayload(
                payload = FcmWakePayload(
                    version = FcmPrivacyEngine.PROTOCOL_VERSION,
                    eventKind = eventKind,
                    timestampMs = nowMs,
                    eventId = safeId,
                    source = "camnode"
                ),
                secretKey32 = key
            )
            val selfTok = SecureCredentialsStore.loadFcmDeviceToken(ctx)
            val targetRole = if (eventKind == FcmWakeEventKind.CAM_STREAM || eventKind == FcmWakeEventKind.CAM_RESET) {
                "camera_node"
            } else {
                "viewers"
            }
            DoorApiClient.relayEncryptedWakeSync(
                cfg = cfg,
                wireSdcm = wire,
                excludeToken = selfTok,
                relayTokenOverride = relayTok,
                targetRole = targetRole
            )
        } catch (_: Exception) {
            false
        } finally {
            key.fill(0)
        }
    }
}
