package com.example.smartdoorcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URL

@Immutable
data class ServerConfig(
    val serverUrl: String,
    val apiToken: String,
    val safeHoldToOpen: Boolean,
    val alertsEnabled: Boolean,
    val connectionMode: String = "webrtc",       // "webrtc" (Direct) or "shared_pc" (Secondary Shared PC AI Stream)
    val darkMode: Boolean = false,               // false = Windows Studio Light (Default), true = Obsidian Night Mode
    val navBarPosition: String = "bottom",       // "bottom" (Default) or "top"
    val operationMode: String = "direct_cloud",  // "direct_cloud" (100% Standalone Default), "hybrid", or "pc_server"
    val confirmOnCellular: Boolean = true,       // Extra safety confirmation when unlocking door over 4G/5G
    val onDeviceAiEnabled: Boolean = true,       // Local ONNX YuNet+SFace + Suspicious Behavior + ROI + Schedules
    val cloudPollSeconds: Int = 0,               // 0 = off (saves Tuya API quota), or 20/30s for background doorbell alerts
    val silentCloseEnabled: Boolean = false,     // Default FALSE: Always send per-session protocol:302 disconnect to prevent camera zombie slots!
    val notifyPeopleFaces: Boolean = true,       // Known & unknown face detection photo alerts
    val notifyMotionAndSecurity: Boolean = true, // Motion, tamper, loitering, repeated & night intrusion alerts
    val notifyNightWatch: Boolean = true,        // Night Watch period start & end notifications
    val notifyScheduledCaptures: Boolean = true, // Scheduled photo & video capture notifications
    val notifyShowPhotos: Boolean = true,        // Embed BigPictureStyle snapshots in status bar notifications
    val notifyDistinctHaptics: Boolean = true,   // Distinct iPhone-style Taptic vibration patterns for alerts & calls
    val powerSaveMode: Boolean = false,          // Throttles static-scene AI vision to save battery & heat
    val autoDisconnectMinutes: Int = 0,          // 0 = off, or 5/10/15m unattended Live Session auto-safe-disconnect
    val preferTurnRelay: Boolean = false,        // Prefer TURN Relay immediately for restrictive 4G/5G CGNAT networks
    val backgroundHeadlessAiEnabled: Boolean = true,       // On-Demand Headless Native WebRTC burst on doorbell/motion (PRIMARY only)
    val backgroundHeadlessAllowCellular: Boolean = true,   // Allow headless bursts on Wi-Fi + 4G/5G (default ON)
    val backgroundHeadlessPeopleVehiclesOnly: Boolean = true, // Alert only on people & vehicles (mute continuous wind shadows)
    val saveSilentShadowEvents: Boolean = false,           // Default FALSE: avoid storing spammy shadow JPEGs & silent cards
    val backgroundHeadlessMinBatteryPct: Int = 10,         // Auto-pause background bursts only below 10% battery (when unplugged)
    val disableAnimations: Boolean = false,                // Swaps root MotionScheme -> InstantMotionScheme & disables shimmer
    val autoCheckUpdates: Boolean = true,                  // 24h WorkManager + optional silent launch GitHub Releases check
    val pulsarInstantEnabled: Boolean = true,              // 1-2s Tuya Message Service (Pulsar WSS) instant doorbell push
    val doorbellFullScreenEnabled: Boolean = true,         // Full-screen incoming call UI over lockscreen + CallStyle banner
    val doorbellRingTimeoutSec: Int = DoorbellCallEngine.DEFAULT_TIMEOUT_SECONDS, // 35..45s ring auto-timeout
    val deviceRole: String = DeviceRole.PRIMARY.wireValue, // "primary" | "family_member" | "home_server_client" | "camera_node"
    val fcmEnabled: Boolean = true,                        // Zero-Knowledge E2EE FCM high-priority wake channel
    val fcmRelayUrl: String = "",                          // Optional 24/7 lightweight relay URL (defaults to serverUrl)
    val cloudFaceSyncEnabled: Boolean = false,             // Zero-Knowledge E2EE Cloud Face Sync (PBKDF2+HKDF passphrase)
    val cloudFaceSyncAutoPush: Boolean = true,             // PRIMARY only: true = auto-sync on every face add/edit/delete; false = manual only
    val roomCameraName: String = "كاميرا الغرفة",           // Customizable neutral label for secondary Android Camera Node
    val roomCameraMotionEnabled: Boolean = true,           // Local motion & intense-movement detector on Camera Node
    val roomCameraAudioEnabled: Boolean = true,            // Continuous local loud-sound detector on Camera Node
    val roomCameraMotionSensitivity: String = CameraNodeSensitivity.MEDIUM.wireValue,
    val roomCameraAudioSensitivity: String = CameraNodeSensitivity.MEDIUM.wireValue,
    val roomCameraFrontDefault: Boolean = false,           // Default lens on Camera Node (false = rear camera)
    val roomCameraRotationDeg: Int = 0                     // Viewer rotation angle: 0 | 90 | 180 | 270
) {
    fun resolvedDeviceRole(): DeviceRole = DeviceRole.fromWire(deviceRole)

    fun effectiveFcmRelayUrl(): String {
        val relay = fcmRelayUrl.trim().trimEnd('/')
        val main = serverUrl.trim().trimEnd('/')
        return when {
            relay.isNotBlank() && !isLoopbackUrl(relay) -> relay
            main.isNotBlank() -> main
            else -> relay
        }
    }

    /** True when a dedicated standalone relay (e.g. Cloudflare Worker) is configured separately from `serverUrl`. */
    fun usesDedicatedFcmRelay(): Boolean {
        val relay = fcmRelayUrl.trim().trimEnd('/')
        if (relay.isBlank() || isLoopbackUrl(relay)) return false
        val main = serverUrl.trim().trimEnd('/')
        return !relay.equals(main, ignoreCase = true)
    }

    companion object {
        fun isLoopbackUrl(raw: String): Boolean = runCatching {
            val host = java.net.URI(raw.trim()).host?.lowercase(java.util.Locale.US)?.trim('[', ']') ?: return false
            host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "0.0.0.0"
        }.getOrDefault(false)
    }
}

@Immutable
data class DoorEventItem(
    val id: String,
    val timestamp: String,
    val kind: String,
    val severity: String,
    val title: String,
    val details: String,
    val snapshotUrl: String?,
    val videoUrl: String?,
    val faceId: String? = null,
    val personName: String? = null,
    val personRole: String? = null,
    val suggestionId: String? = null
)

@Immutable
data class FaceItem(
    val id: String,
    val name: String,
    val role: String,
    val createdAt: String,
    val imageUrl: String,
    val sampleCount: Int = 1,
    val learningPercent: Int = 30,
    val avgQuality: Float = 55f,
    val pendingSuggestionsCount: Int = 0
)

@Immutable
data class ScheduleItem(
    val id: String,
    val name: String,
    val enabled: Boolean,
    val mode: String,
    val startTime: String,
    val endTime: String,
    val intervalSeconds: Int,
    val retentionDays: Int,
    val days: List<Int> = listOf(0, 1, 2, 3, 4, 5, 6)
)

@Immutable
data class RecordingItem(
    val filename: String,
    val folder: String,
    val kind: String,
    val url: String,
    val sizeBytes: Long,
    val modifiedAt: String,
    val modifiedUnix: Long,
    val customTitle: String? = null,
    val faceId: String? = null,
    val personName: String? = null,
    val personRole: String? = null,
    val faceImageUrl: String? = null
)

@Immutable
data class HealthStatus(
    val ok: Boolean,
    val deviceOnline: Boolean,
    val sdFreeGb: Double,
    val sdTotalGb: Double,
    val motionSwitch: Boolean,
    val recordSwitch: Boolean = true,
    val basicFlip: Boolean,
    val basicOsd: Boolean,
    val doorCloseEnabled: Boolean,
    val aiOnline: Boolean,
    val liveFramesFresh: Boolean,
    val suspiciousActive: Boolean,
    val suspiciousReason: String,
    val recordingActive: Boolean,
    val error: String? = null
)

fun stripEmojis(input: String): String {
    val sb = StringBuilder(input.length)
    var i = 0
    while (i < input.length) {
        val cp = input.codePointAt(i)
        val count = Character.charCount(cp)
        val isEmoji = (cp in 0x1F300..0x1FAFF) || (cp in 0x2600..0x27BF) || cp == 0xFE0F
        if (!isEmoji) sb.appendCodePoint(cp)
        i += count
    }
    return sb.toString().trim()
}

object AppPrefs {
    private const val PREF = "smart_door_cam_prefs"
    private const val KEY_URL = "server_url"
    private const val KEY_TOKEN = "api_token"
    private const val KEY_HOLD = "safe_hold_to_open"
    private const val KEY_ALERTS = "alerts_enabled"
    private const val KEY_CONN_MODE = "connection_mode"
    private const val KEY_DARK_MODE = "dark_mode"
    private const val KEY_NAV_POS = "nav_bar_position"
    private const val KEY_OP_MODE = "operation_mode"
    private const val KEY_CONFIRM_CELL = "confirm_on_cellular"
    private const val KEY_ONDEVICE_AI = "on_device_ai_enabled"
    private const val KEY_CLOUD_POLL = "cloud_poll_seconds"
    private const val KEY_CLOUD_POLL_V3405_MIG = "cloud_poll_v3405_migrated"
    private const val KEY_SILENT_CLOSE = "silent_close_enabled"
    private const val KEY_SILENT_V316_MIG = "silent_close_v316_migrated"
    private const val KEY_NOTIFY_PEOPLE = "notify_people_faces"
    private const val KEY_NOTIFY_SECURITY = "notify_motion_security"
    private const val KEY_NOTIFY_NIGHT_WATCH = "notify_night_watch"
    private const val KEY_NOTIFY_SCHEDULED = "notify_scheduled_captures"
    private const val KEY_NOTIFY_PHOTOS = "notify_show_photos"
    private const val KEY_NOTIFY_HAPTICS = "notify_distinct_haptics"
    private const val KEY_POWER_SAVE = "power_save_mode"
    private const val KEY_AUTO_DISCONNECT_MIN = "auto_disconnect_minutes"
    private const val KEY_PREFER_RELAY = "prefer_turn_relay"
    private const val KEY_BG_HEADLESS_AI = "bg_headless_ai_enabled"
    private const val KEY_BG_HEADLESS_CELL = "bg_headless_allow_cellular"
    private const val KEY_BG_HEADLESS_PV_ONLY = "bg_headless_people_vehicles_only"
    private const val KEY_SAVE_SILENT_SHADOWS = "save_silent_shadow_events"
    private const val KEY_BG_HEADLESS_MIN_BAT = "bg_headless_min_battery_pct"
    private const val KEY_DISABLE_ANIMATIONS = "disable_animations"
    private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
    private const val KEY_PULSAR_INSTANT = "pulsar_instant_enabled"
    private const val KEY_DOORBELL_FULLSCREEN = "doorbell_fullscreen_enabled"
    private const val KEY_DOORBELL_RING_TIMEOUT = "doorbell_ring_timeout_sec"
    private const val KEY_DEVICE_ROLE = "device_role"
    private const val KEY_FCM_ENABLED = "fcm_wake_enabled"
    private const val KEY_FCM_RELAY_URL = "fcm_relay_url"
    private const val KEY_CLOUD_FACE_SYNC_ENABLED = "cloud_face_sync_enabled"
    private const val KEY_CLOUD_FACE_SYNC_AUTO_PUSH = "cloud_face_sync_auto_push"
    private const val KEY_ROOM_CAM_NAME = "room_camera_name"
    private const val KEY_ROOM_CAM_MOTION = "room_camera_motion_enabled"
    private const val KEY_ROOM_CAM_AUDIO = "room_camera_audio_enabled"
    private const val KEY_ROOM_CAM_MOTION_SENS = "room_camera_motion_sensitivity"
    private const val KEY_ROOM_CAM_AUDIO_SENS = "room_camera_audio_sensitivity"
    private const val KEY_ROOM_CAM_FRONT = "room_camera_front_default"
    private const val KEY_ROOM_CAM_ROTATION = "room_camera_rotation_deg"

    private val prefsLock = Any()

    @Volatile
    private var cachedConfig: ServerConfig? = null

    /**
     * Ultra-fast main-thread-safe loader reading ONLY lightweight UI flags (ZERO Keystore Binder IPC!).
     * Call `load(context)` on Dispatchers.IO immediately afterward to hydrate the encrypted API token.
     */
    fun loadFastUiOnly(context: Context): ServerConfig {
        DoorApiClient.appContext = context.applicationContext
        cachedConfig?.let { return it }
        val sp = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val savedMode = sp.getString(KEY_CONN_MODE, "webrtc") ?: "webrtc"
        val savedNav = sp.getString(KEY_NAV_POS, "bottom") ?: "bottom"
        val savedOp = sp.getString(KEY_OP_MODE, "direct_cloud") ?: "direct_cloud"
        return ServerConfig(
            serverUrl = sp.getString(KEY_URL, "https://192.168.1.100:8787") ?: "https://192.168.1.100:8787",
            apiToken = "",
            safeHoldToOpen = sp.getBoolean(KEY_HOLD, false),
            alertsEnabled = sp.getBoolean(KEY_ALERTS, true),
            connectionMode = if (savedMode == "shared_pc") "shared_pc" else "webrtc",
            darkMode = sp.getBoolean(KEY_DARK_MODE, false),
            navBarPosition = if (savedNav == "top") "top" else "bottom",
            operationMode = when (savedOp) {
                "pc_server", "hybrid" -> savedOp
                else -> "direct_cloud"
            },
            confirmOnCellular = sp.getBoolean(KEY_CONFIRM_CELL, true),
            onDeviceAiEnabled = sp.getBoolean(KEY_ONDEVICE_AI, true),
            cloudPollSeconds = sp.getInt(KEY_CLOUD_POLL, 0).let { raw ->
                if (!sp.getBoolean(KEY_CLOUD_POLL_V3405_MIG, false) && raw in 1..179) 0 else raw
            },
            silentCloseEnabled = if (sp.getBoolean(KEY_SILENT_V316_MIG, false)) sp.getBoolean(KEY_SILENT_CLOSE, false) else false,
            notifyPeopleFaces = sp.getBoolean(KEY_NOTIFY_PEOPLE, true),
            notifyMotionAndSecurity = sp.getBoolean(KEY_NOTIFY_SECURITY, true),
            notifyNightWatch = sp.getBoolean(KEY_NOTIFY_NIGHT_WATCH, true),
            notifyScheduledCaptures = sp.getBoolean(KEY_NOTIFY_SCHEDULED, true),
            notifyShowPhotos = sp.getBoolean(KEY_NOTIFY_PHOTOS, true),
            notifyDistinctHaptics = sp.getBoolean(KEY_NOTIFY_HAPTICS, true),
            powerSaveMode = sp.getBoolean(KEY_POWER_SAVE, false),
            autoDisconnectMinutes = sp.getInt(KEY_AUTO_DISCONNECT_MIN, 0),
            preferTurnRelay = sp.getBoolean(KEY_PREFER_RELAY, false),
            backgroundHeadlessAiEnabled = sp.getBoolean(KEY_BG_HEADLESS_AI, true),
            backgroundHeadlessAllowCellular = sp.getBoolean(KEY_BG_HEADLESS_CELL, true),
            backgroundHeadlessPeopleVehiclesOnly = sp.getBoolean(KEY_BG_HEADLESS_PV_ONLY, true),
            saveSilentShadowEvents = sp.getBoolean(KEY_SAVE_SILENT_SHADOWS, false),
            backgroundHeadlessMinBatteryPct = sp.getInt(KEY_BG_HEADLESS_MIN_BAT, 10).coerceIn(5, 50),
            disableAnimations = sp.getBoolean(KEY_DISABLE_ANIMATIONS, false),
            autoCheckUpdates = sp.getBoolean(KEY_AUTO_CHECK_UPDATES, true),
            pulsarInstantEnabled = sp.getBoolean(KEY_PULSAR_INSTANT, true),
            doorbellFullScreenEnabled = sp.getBoolean(KEY_DOORBELL_FULLSCREEN, true),
            doorbellRingTimeoutSec = DoorbellCallEngine.clampTimeoutSeconds(
                sp.getInt(KEY_DOORBELL_RING_TIMEOUT, DoorbellCallEngine.DEFAULT_TIMEOUT_SECONDS)
            ),
            deviceRole = DeviceRole.fromWire(sp.getString(KEY_DEVICE_ROLE, DeviceRole.PRIMARY.wireValue)).wireValue,
            fcmEnabled = sp.getBoolean(KEY_FCM_ENABLED, true),
            fcmRelayUrl = sp.getString(KEY_FCM_RELAY_URL, "") ?: "",
            cloudFaceSyncEnabled = sp.getBoolean(KEY_CLOUD_FACE_SYNC_ENABLED, false),
            cloudFaceSyncAutoPush = sp.getBoolean(KEY_CLOUD_FACE_SYNC_AUTO_PUSH, true),
            roomCameraName = sp.getString(KEY_ROOM_CAM_NAME, "كاميرا الغرفة")?.ifBlank { "كاميرا الغرفة" } ?: "كاميرا الغرفة",
            roomCameraMotionEnabled = sp.getBoolean(KEY_ROOM_CAM_MOTION, true),
            roomCameraAudioEnabled = sp.getBoolean(KEY_ROOM_CAM_AUDIO, true),
            roomCameraMotionSensitivity = CameraNodeSensitivity.fromWire(sp.getString(KEY_ROOM_CAM_MOTION_SENS, "medium")).wireValue,
            roomCameraAudioSensitivity = CameraNodeSensitivity.fromWire(sp.getString(KEY_ROOM_CAM_AUDIO_SENS, "medium")).wireValue,
            roomCameraFrontDefault = sp.getBoolean(KEY_ROOM_CAM_FRONT, false),
            roomCameraRotationDeg = ((sp.getInt(KEY_ROOM_CAM_ROTATION, 0) % 360) + 360) % 360
        )
    }

    fun load(context: Context): ServerConfig {
        DoorApiClient.appContext = context.applicationContext
        cachedConfig?.let { return it }
        synchronized(prefsLock) {
            cachedConfig?.let { return it }
            val appCtx = context.applicationContext
            val sp = appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            if (!sp.getBoolean(KEY_SILENT_V316_MIG, false)) {
                // One-time migration to clean per-session protocol:302 disconnect so closed/stalled streams NEVER leak camera slots!
                sp.edit().putBoolean(KEY_SILENT_CLOSE, false).putBoolean(KEY_SILENT_V316_MIG, true).apply()
            }
            if (!sp.getBoolean(KEY_CLOUD_POLL_V3405_MIG, false)) {
                // One-time quota-safety migration: legacy 15/20/30s HTTP shadow polling burns up to 172,800 Tuya API
                // calls/month (6.6x the 26,000 trial quota). Reset to 0 so instant Pulsar WSS handles alerts at 0 API cost.
                val prevPoll = sp.getInt(KEY_CLOUD_POLL, 0)
                val ed = sp.edit().putBoolean(KEY_CLOUD_POLL_V3405_MIG, true)
                if (prevPoll in 1..179) ed.putInt(KEY_CLOUD_POLL, 0)
                ed.apply()
            }
            val savedMode = sp.getString(KEY_CONN_MODE, "webrtc") ?: "webrtc"
            val savedNav = sp.getString(KEY_NAV_POS, "bottom") ?: "bottom"
            val savedOp = sp.getString(KEY_OP_MODE, "direct_cloud") ?: "direct_cloud"
            // Transparent one-time migration of legacy plaintext api_token -> Android Keystore AES-256-GCM vault
            val legacyPlainTok = sp.getString(KEY_TOKEN, null)
            if (!legacyPlainTok.isNullOrBlank()) {
                runCatching {
                    SecureCredentialsStore.saveApiToken(appCtx, legacyPlainTok)
                    sp.edit().remove(KEY_TOKEN).apply()
                }
            } else if (sp.contains(KEY_TOKEN)) {
                sp.edit().remove(KEY_TOKEN).apply()
            }
            val effectiveTok = SecureCredentialsStore.loadApiToken(appCtx)
            return ServerConfig(
                serverUrl = sp.getString(KEY_URL, "https://192.168.1.100:8787") ?: "https://192.168.1.100:8787",
                apiToken = effectiveTok,
                safeHoldToOpen = sp.getBoolean(KEY_HOLD, false),
                alertsEnabled = sp.getBoolean(KEY_ALERTS, true),
                connectionMode = if (savedMode == "shared_pc") "shared_pc" else "webrtc",
                darkMode = sp.getBoolean(KEY_DARK_MODE, false),
                navBarPosition = if (savedNav == "top") "top" else "bottom",
                operationMode = when (savedOp) {
                    "pc_server", "hybrid" -> savedOp
                    else -> "direct_cloud"
                },
                confirmOnCellular = sp.getBoolean(KEY_CONFIRM_CELL, true),
                onDeviceAiEnabled = sp.getBoolean(KEY_ONDEVICE_AI, true),
                cloudPollSeconds = sp.getInt(KEY_CLOUD_POLL, 0).let { raw ->
                if (!sp.getBoolean(KEY_CLOUD_POLL_V3405_MIG, false) && raw in 1..179) 0 else raw
            },
                silentCloseEnabled = sp.getBoolean(KEY_SILENT_CLOSE, false),
                notifyPeopleFaces = sp.getBoolean(KEY_NOTIFY_PEOPLE, true),
                notifyMotionAndSecurity = sp.getBoolean(KEY_NOTIFY_SECURITY, true),
                notifyNightWatch = sp.getBoolean(KEY_NOTIFY_NIGHT_WATCH, true),
                notifyScheduledCaptures = sp.getBoolean(KEY_NOTIFY_SCHEDULED, true),
                notifyShowPhotos = sp.getBoolean(KEY_NOTIFY_PHOTOS, true),
                notifyDistinctHaptics = sp.getBoolean(KEY_NOTIFY_HAPTICS, true),
                powerSaveMode = sp.getBoolean(KEY_POWER_SAVE, false),
                autoDisconnectMinutes = sp.getInt(KEY_AUTO_DISCONNECT_MIN, 0),
                preferTurnRelay = sp.getBoolean(KEY_PREFER_RELAY, false),
                backgroundHeadlessAiEnabled = sp.getBoolean(KEY_BG_HEADLESS_AI, true),
                backgroundHeadlessAllowCellular = sp.getBoolean(KEY_BG_HEADLESS_CELL, true),
                backgroundHeadlessPeopleVehiclesOnly = sp.getBoolean(KEY_BG_HEADLESS_PV_ONLY, true),
                saveSilentShadowEvents = sp.getBoolean(KEY_SAVE_SILENT_SHADOWS, false),
                backgroundHeadlessMinBatteryPct = sp.getInt(KEY_BG_HEADLESS_MIN_BAT, 10).coerceIn(5, 50),
                disableAnimations = sp.getBoolean(KEY_DISABLE_ANIMATIONS, false),
                autoCheckUpdates = sp.getBoolean(KEY_AUTO_CHECK_UPDATES, true),
                pulsarInstantEnabled = sp.getBoolean(KEY_PULSAR_INSTANT, true),
                doorbellFullScreenEnabled = sp.getBoolean(KEY_DOORBELL_FULLSCREEN, true),
                doorbellRingTimeoutSec = DoorbellCallEngine.clampTimeoutSeconds(
                    sp.getInt(KEY_DOORBELL_RING_TIMEOUT, DoorbellCallEngine.DEFAULT_TIMEOUT_SECONDS)
                ),
                deviceRole = DeviceRole.fromWire(sp.getString(KEY_DEVICE_ROLE, DeviceRole.PRIMARY.wireValue)).wireValue,
                fcmEnabled = sp.getBoolean(KEY_FCM_ENABLED, true),
                fcmRelayUrl = sp.getString(KEY_FCM_RELAY_URL, "") ?: "",
                cloudFaceSyncEnabled = sp.getBoolean(KEY_CLOUD_FACE_SYNC_ENABLED, false),
                cloudFaceSyncAutoPush = sp.getBoolean(KEY_CLOUD_FACE_SYNC_AUTO_PUSH, true),
                roomCameraName = sp.getString(KEY_ROOM_CAM_NAME, "كاميرا الغرفة")?.ifBlank { "كاميرا الغرفة" } ?: "كاميرا الغرفة",
                roomCameraMotionEnabled = sp.getBoolean(KEY_ROOM_CAM_MOTION, true),
                roomCameraAudioEnabled = sp.getBoolean(KEY_ROOM_CAM_AUDIO, true),
                roomCameraMotionSensitivity = CameraNodeSensitivity.fromWire(sp.getString(KEY_ROOM_CAM_MOTION_SENS, "medium")).wireValue,
                roomCameraAudioSensitivity = CameraNodeSensitivity.fromWire(sp.getString(KEY_ROOM_CAM_AUDIO_SENS, "medium")).wireValue,
                roomCameraFrontDefault = sp.getBoolean(KEY_ROOM_CAM_FRONT, false),
                roomCameraRotationDeg = ((sp.getInt(KEY_ROOM_CAM_ROTATION, 0) % 360) + 360) % 360
            ).also { cachedConfig = it }
        }
    }

    fun save(context: Context, cfg: ServerConfig) {
        synchronized(prefsLock) {
            val cleanCfg = cfg.copy(
                serverUrl = cfg.serverUrl.trim().trimEnd('/'),
                apiToken = cfg.apiToken.trim(),
                connectionMode = if (cfg.connectionMode == "shared_pc") "shared_pc" else "webrtc",
                navBarPosition = if (cfg.navBarPosition == "top") "top" else "bottom",
                deviceRole = DeviceRole.fromWire(cfg.deviceRole).wireValue,
                fcmRelayUrl = cfg.fcmRelayUrl.trim().trimEnd('/')
            )
            cachedConfig = cleanCfg
            val appCtx = context.applicationContext
            SecureCredentialsStore.saveApiToken(appCtx, cleanCfg.apiToken)
            appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
                .putString(KEY_URL, cleanCfg.serverUrl)
                .remove(KEY_TOKEN)
                .putBoolean(KEY_HOLD, cleanCfg.safeHoldToOpen)
                .putBoolean(KEY_ALERTS, cleanCfg.alertsEnabled)
                .putString(KEY_CONN_MODE, cleanCfg.connectionMode)
                .putBoolean(KEY_DARK_MODE, cleanCfg.darkMode)
                .putString(KEY_NAV_POS, cleanCfg.navBarPosition)
                .putString(KEY_OP_MODE, cleanCfg.operationMode)
                .putBoolean(KEY_CONFIRM_CELL, cleanCfg.confirmOnCellular)
                .putBoolean(KEY_ONDEVICE_AI, cleanCfg.onDeviceAiEnabled)
                .putInt(KEY_CLOUD_POLL, cleanCfg.cloudPollSeconds)
                .putBoolean(KEY_SILENT_CLOSE, cleanCfg.silentCloseEnabled)
                .putBoolean(KEY_NOTIFY_PEOPLE, cleanCfg.notifyPeopleFaces)
                .putBoolean(KEY_NOTIFY_SECURITY, cleanCfg.notifyMotionAndSecurity)
                .putBoolean(KEY_NOTIFY_NIGHT_WATCH, cleanCfg.notifyNightWatch)
                .putBoolean(KEY_NOTIFY_SCHEDULED, cleanCfg.notifyScheduledCaptures)
                .putBoolean(KEY_NOTIFY_PHOTOS, cleanCfg.notifyShowPhotos)
                .putBoolean(KEY_NOTIFY_HAPTICS, cleanCfg.notifyDistinctHaptics)
                .putBoolean(KEY_POWER_SAVE, cleanCfg.powerSaveMode)
                .putInt(KEY_AUTO_DISCONNECT_MIN, cleanCfg.autoDisconnectMinutes.coerceIn(0, 60))
                .putBoolean(KEY_PREFER_RELAY, cleanCfg.preferTurnRelay)
                .putBoolean(KEY_BG_HEADLESS_AI, cleanCfg.backgroundHeadlessAiEnabled)
                .putBoolean(KEY_BG_HEADLESS_CELL, cleanCfg.backgroundHeadlessAllowCellular)
                .putBoolean(KEY_BG_HEADLESS_PV_ONLY, cleanCfg.backgroundHeadlessPeopleVehiclesOnly)
                .putBoolean(KEY_SAVE_SILENT_SHADOWS, cleanCfg.saveSilentShadowEvents)
                .putInt(KEY_BG_HEADLESS_MIN_BAT, cleanCfg.backgroundHeadlessMinBatteryPct.coerceIn(5, 50))
                .putBoolean(KEY_DISABLE_ANIMATIONS, cleanCfg.disableAnimations)
                .putBoolean(KEY_AUTO_CHECK_UPDATES, cleanCfg.autoCheckUpdates)
                .putBoolean(KEY_PULSAR_INSTANT, cleanCfg.pulsarInstantEnabled)
                .putBoolean(KEY_DOORBELL_FULLSCREEN, cleanCfg.doorbellFullScreenEnabled)
                .putInt(
                    KEY_DOORBELL_RING_TIMEOUT,
                    DoorbellCallEngine.clampTimeoutSeconds(cleanCfg.doorbellRingTimeoutSec)
                )
                .putString(KEY_DEVICE_ROLE, cleanCfg.deviceRole)
                .putBoolean(KEY_FCM_ENABLED, cleanCfg.fcmEnabled)
                .putString(KEY_FCM_RELAY_URL, cleanCfg.fcmRelayUrl)
                .putBoolean(KEY_CLOUD_FACE_SYNC_ENABLED, cleanCfg.cloudFaceSyncEnabled)
                .putBoolean(KEY_CLOUD_FACE_SYNC_AUTO_PUSH, cleanCfg.cloudFaceSyncAutoPush)
                .putString(KEY_ROOM_CAM_NAME, cleanCfg.roomCameraName.trim().ifBlank { "كاميرا الغرفة" })
                .putBoolean(KEY_ROOM_CAM_MOTION, cleanCfg.roomCameraMotionEnabled)
                .putBoolean(KEY_ROOM_CAM_AUDIO, cleanCfg.roomCameraAudioEnabled)
                .putString(KEY_ROOM_CAM_MOTION_SENS, CameraNodeSensitivity.fromWire(cleanCfg.roomCameraMotionSensitivity).wireValue)
                .putString(KEY_ROOM_CAM_AUDIO_SENS, CameraNodeSensitivity.fromWire(cleanCfg.roomCameraAudioSensitivity).wireValue)
                .putBoolean(KEY_ROOM_CAM_FRONT, cleanCfg.roomCameraFrontDefault)
                .putInt(KEY_ROOM_CAM_ROTATION, ((cleanCfg.roomCameraRotationDeg % 360) + 360) % 360)
                .apply()
        }
    }
}

object DoorApiClient {
    @Volatile
    var appContext: Context? = null

    private fun openConn(cfg: ServerConfig, path: String, method: String = "GET", timeoutMs: Int = 8000): HttpURLConnection {
        val base = LanTlsTrust.normalizeLanServerUrl(cfg.serverUrl)
        if (!SecurityCrypto.isAllowedServerUrl(base)) {
            throw SecurityException("يُحظر الاتصال غير المشفر عبر الإنترنت — استخدم HTTPS أو عنوان شبكة منزلية محلية فقط")
        }
        val parsed = URL("$base$path")
        val conn = parsed.openConnection() as HttpURLConnection
        LanTlsTrust.configureConnection(appContext, conn, parsed.host)
        conn.requestMethod = method
        conn.instanceFollowRedirects = false
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        if (cfg.apiToken.isNotBlank()) {
            conn.setRequestProperty("Authorization", "Bearer ${cfg.apiToken}")
        }
        if (method == "POST" || method == "PUT") {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.doOutput = true
        }
        return conn
    }

    private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        stream.use { inp ->
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) return null
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    /**
     * Resolves the FCM relay target URL & isolated Bearer token without EVER leaking credentials cross-host:
     * - Dedicated standalone relay (e.g. Cloudflare Worker): uses ONLY `relayTokenOverride` (never `cfg.apiToken`).
     * - Home PC server fallback (`cfg.serverUrl`): uses ONLY `cfg.apiToken` (never `relayTokenOverride`).
     */
    fun resolveRelayTarget(cfg: ServerConfig, relayTokenOverride: String): Pair<String, String> {
        val targetUrl = cfg.effectiveFcmRelayUrl()
        val authToken = if (cfg.usesDedicatedFcmRelay()) {
            relayTokenOverride.trim()
        } else {
            cfg.apiToken.trim()
        }
        return targetUrl to authToken
    }

    data class FcmRegisterResult(
        val ok: Boolean,
        val message: String,
        val remoteKeyFingerprint: String = "",
        val primaryCount: Int = -1,
        val tuyaCronConfigured: Boolean = false
    )

    fun registerFcmTokenSync(
        cfg: ServerConfig,
        token: String,
        role: DeviceRole,
        label: String,
        relayTokenOverride: String = ""
    ): FcmRegisterResult {
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank()) {
            return FcmRegisterResult(false, "أضف رابط الوسيط السحابي ورمز الوصول أولاً")
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val body = JSONObject()
            .put("token", token.trim())
            .put("role", role.wireValue)
            .put("label", stripEmojis(label).take(48))
        val res = requestJsonSync(targetCfg, "/api/fcm/register", "POST", body)
        val ok = res.optBoolean("ok", false)
        val rawErr = res.optString("error", "").trim()
        val msg = if (ok) {
            "تم ربط الجهاز بالإشعارات الفورية بنجاح"
        } else if (rawErr.any { it in '\u0600'..'\u06FF' } && rawErr.length <= 90) {
            rawErr
        } else {
            "تعذر الاتصال بالوسيط — تحقق من الرابط ورمز الوصول والشبكة"
        }
        return FcmRegisterResult(
            ok = ok,
            message = msg,
            remoteKeyFingerprint = res.optString("key_fingerprint", "").trim().uppercase(java.util.Locale.US),
            primaryCount = if (res.has("primary_count")) res.optInt("primary_count", -1) else -1,
            tuyaCronConfigured = res.optBoolean("tuya_cron_configured", false)
        )
    }

    fun unregisterFcmTokenSync(
        cfg: ServerConfig,
        token: String,
        relayTokenOverride: String = ""
    ): Boolean {
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank() || token.isBlank()) return false
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val body = JSONObject().put("token", token.trim())
        return requestJsonSync(targetCfg, "/api/fcm/unregister", "POST", body).optBoolean("ok", false)
    }

    fun uploadFcmFamilyKeySync(
        cfg: ServerConfig,
        keyBytes32: ByteArray,
        relayTokenOverride: String = ""
    ): Pair<Boolean, String> {
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank()) {
            return false to "أضف رابط الوسيط السحابي ورمز الوصول أولاً"
        }
        if (keyBytes32.size != FcmPrivacyEngine.KEY_BYTES_LEN) {
            return false to "صيغة المفتاح العائلي غير صالحة"
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val keyB64 = java.util.Base64.getEncoder().encodeToString(keyBytes32)
        val body = JSONObject().put("key_b64", keyB64)
        val res = requestJsonSync(targetCfg, "/api/fcm/key", "POST", body)
        val ok = res.optBoolean("ok", false)
        val rawErr = res.optString("error", "").trim()
        val msg = if (ok) {
            "تم ربط الجهاز ومزامنة المفتاح العائلي مع الوسيط بنجاح"
        } else if (rawErr.any { it in '\u0600'..'\u06FF' } && rawErr.length <= 90) {
            rawErr
        } else {
            "تم تسجيل الهاتف لكن تعذر مزامنة المفتاح مع الوسيط"
        }
        return ok to msg
    }

    /** Sends an already-encrypted Zero-Knowledge `SDCM1:` wake envelope to the standalone Cloudflare relay. */
    fun relayEncryptedWakeSync(
        cfg: ServerConfig,
        wireSdcm: String,
        excludeToken: String = "",
        relayTokenOverride: String = "",
        targetRole: String = ""
    ): Boolean {
        if (!wireSdcm.startsWith(FcmPrivacyEngine.WIRE_PREFIX) ||
            wireSdcm.toByteArray(Charsets.UTF_8).size >= FcmPrivacyEngine.MAX_WIRE_BYTES
        ) {
            return false
        }
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) {
            return false
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val body = JSONObject().put("sdcm", wireSdcm)
        if (excludeToken.isNotBlank()) {
            body.put("exclude_token", excludeToken.trim())
        }
        val cleanTarget = targetRole.trim().lowercase(java.util.Locale.US)
        if (cleanTarget == "viewers" || cleanTarget == "camera_node") {
            body.put("target_role", cleanTarget)
        }
        return requestJsonSync(targetCfg, "/api/fcm/wake", "POST", body).optBoolean("ok", false)
    }

    /** Uploads an already-encrypted ephemeral `SDCP1:` doorway photo blob (120s TTL) to the standalone relay. */
    fun uploadEncryptedRelayPhotoSync(
        cfg: ServerConfig,
        eventId: String,
        wireSdcp: String,
        relayTokenOverride: String = ""
    ): Boolean {
        val cleanId = eventId.trim()
        if (cleanId.length < 4 || !wireSdcp.startsWith(FcmPrivacyEngine.PHOTO_WIRE_PREFIX) ||
            wireSdcp.length > FcmPrivacyEngine.MAX_PHOTO_WIRE_BYTES
        ) {
            return false
        }
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) {
            return false
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val body = JSONObject()
            .put("id", cleanId)
            .put("sdcp", wireSdcp)
        return requestJsonSync(targetCfg, "/api/fcm/photo", "POST", body).optBoolean("ok", false)
    }

    /** Fetches an opaque ephemeral `SDCP1:` encrypted photo blob from the standalone relay; returns `(actualEventId, wireSdcp)`. */
    fun fetchEncryptedRelayPhotoSync(
        cfg: ServerConfig,
        eventId: String,
        allowLatestFallback: Boolean = false,
        relayTokenOverride: String = ""
    ): Pair<String, String>? {
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) {
            return null
        }
        val cleanId = eventId.trim().replace(Regex("[^A-Za-z0-9._-]"), "").take(64).ifBlank { "latest" }
        val encodedId = java.net.URLEncoder.encode(cleanId, "UTF-8")
        val path = buildString {
            append("/api/fcm/photo?id=")
            append(encodedId)
            if (allowLatestFallback) append("&allow_latest=1")
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val res = requestJsonSync(targetCfg, path, "GET")
        if (!res.optBoolean("ok", false)) return null
        val actualId = res.optString("id", "").trim()
        val sdcp = res.optString("sdcp", "").trim()
        if (actualId.isEmpty() || !sdcp.startsWith(FcmPrivacyEngine.PHOTO_WIRE_PREFIX)) return null
        return actualId to sdcp
    }

    data class CloudFacesVaultResponse(
        val ok: Boolean,
        val notFound: Boolean = false,
        val unchanged: Boolean = false,
        val sdcfs: String = "",
        val sha256: String = "",
        val rev: Long = 0L,
        val updatedAtMs: Long = 0L,
        val sizeBytes: Int = 0,
        val errorMessage: String = ""
    )

    private fun exchangeCloudFacesJsonSync(
        cfg: ServerConfig,
        path: String,
        method: String,
        bodyBytes: ByteArray? = null,
        relayTokenOverride: String = ""
    ): Pair<Int, JSONObject> {
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) {
            return 0 to JSONObject().put("ok", false).put("error", "أضف رابط الوسيط السحابي ورمز الوصول أولاً")
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        var conn: HttpURLConnection? = null
        return try {
            conn = openConn(targetCfg, path, method, timeoutMs = 18_000)
            conn.setRequestProperty("User-Agent", "SmartDoorCam-Android/${BuildConfig.VERSION_NAME}")
            if (bodyBytes != null && (method == "POST" || method == "PUT")) {
                conn.outputStream.use { it.write(bodyBytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.let { readBoundedBytes(it, maxBytes = CloudFaceSyncEngine.MAX_WIRE_BYTES + 65_536) }
            val text = raw?.let { String(it, Charsets.UTF_8) } ?: "{}"
            val json = runCatching { JSONObject(text) }.getOrElse { JSONObject().put("ok", false) }
            code to json
        } catch (_: Exception) {
            0 to JSONObject().put("ok", false).put("error", "تعذر الاتصال بالوسيط السحابي — تحقق من الشبكة")
        } finally {
            conn?.disconnect()
        }
    }

    /** Uploads an opaque locally-encrypted `SDCFS1:` cloud face vault to the standalone Cloudflare relay. */
    fun uploadEncryptedCloudFacesSync(
        cfg: ServerConfig,
        wireSdcfs: String,
        rev: Long = System.currentTimeMillis(),
        relayTokenOverride: String = ""
    ): CloudFacesVaultResponse {
        val trimmed = wireSdcfs.trim()
        if (!trimmed.startsWith(CloudFaceSyncEngine.WIRE_PREFIX) ||
            trimmed.length > CloudFaceSyncEngine.MAX_WIRE_BYTES
        ) {
            return CloudFacesVaultResponse(ok = false, errorMessage = "صيغة حزمة الوجوه المشفّرة غير صالحة")
        }
        val body = JSONObject().put("sdcfs", trimmed).put("rev", rev).toString().toByteArray(Charsets.UTF_8)
        val (code, res) = exchangeCloudFacesJsonSync(cfg, "/api/fcm/faces", "POST", body, relayTokenOverride)
        val ok = code in 200..299 && res.optBoolean("ok", false)
        return CloudFacesVaultResponse(
            ok = ok,
            sha256 = res.optString("sha256", "").trim().lowercase(java.util.Locale.US),
            rev = res.optLong("rev", rev),
            updatedAtMs = res.optLong("updated_at", System.currentTimeMillis()),
            sizeBytes = res.optInt("size_bytes", trimmed.length),
            errorMessage = if (ok) "" else res.optString("error", "تعذر رفع النسخة المشفّرة")
        )
    }

    /** Ultra-lightweight (~140 B) metadata check for the encrypted cloud faces vault (`0 KB` blob transfer). */
    fun fetchEncryptedCloudFacesMetaSync(
        cfg: ServerConfig,
        relayTokenOverride: String = ""
    ): CloudFacesVaultResponse {
        val (code, res) = exchangeCloudFacesJsonSync(cfg, "/api/fcm/faces?meta=1", "GET", null, relayTokenOverride)
        if (code == 404) {
            return CloudFacesVaultResponse(ok = false, notFound = true, errorMessage = "لا توجد نسخة وجوه مرفوعة بعد")
        }
        val ok = code in 200..299 && res.optBoolean("ok", false)
        return CloudFacesVaultResponse(
            ok = ok,
            sha256 = res.optString("sha256", "").trim().lowercase(java.util.Locale.US),
            rev = res.optLong("rev", 0L),
            updatedAtMs = res.optLong("updated_at", 0L),
            sizeBytes = res.optInt("size_bytes", 0),
            errorMessage = if (ok) "" else res.optString("error", "تعذر فحص حالة المزامنة السحابية")
        )
    }

    /** Downloads the opaque `SDCFS1:` encrypted cloud faces vault with optional SHA-256 delta check. */
    fun downloadEncryptedCloudFacesSync(
        cfg: ServerConfig,
        ifNoneMatchSha256: String = "",
        relayTokenOverride: String = ""
    ): CloudFacesVaultResponse {
        val cleanSha = ifNoneMatchSha256.trim().lowercase(java.util.Locale.US)
        val path = if (Regex("^[0-9a-f]{64}$").matches(cleanSha)) {
            "/api/fcm/faces?if_none_match=$cleanSha"
        } else {
            "/api/fcm/faces"
        }
        val (code, res) = exchangeCloudFacesJsonSync(cfg, path, "GET", null, relayTokenOverride)
        if (code == 404) {
            return CloudFacesVaultResponse(ok = false, notFound = true, errorMessage = "لا توجد نسخة وجوه مرفوعة من الهاتف الرئيسي بعد")
        }
        val ok = code in 200..299 && res.optBoolean("ok", false)
        val unchanged = ok && res.optBoolean("unchanged", false)
        return CloudFacesVaultResponse(
            ok = ok,
            unchanged = unchanged,
            sdcfs = if (unchanged) "" else res.optString("sdcfs", "").trim(),
            sha256 = res.optString("sha256", "").trim().lowercase(java.util.Locale.US),
            rev = res.optLong("rev", 0L),
            updatedAtMs = res.optLong("updated_at", 0L),
            sizeBytes = res.optInt("size_bytes", 0),
            errorMessage = if (ok) "" else res.optString("error", "تعذر تحميل حزمة الوجوه السحابية")
        )
    }

    /** Permanently deletes the encrypted `SDCFS1:` cloud faces vault from Cloudflare KV. */
    fun deleteEncryptedCloudFacesSync(
        cfg: ServerConfig,
        relayTokenOverride: String = ""
    ): Pair<Boolean, String> {
        val (code, res) = exchangeCloudFacesJsonSync(cfg, "/api/fcm/faces", "DELETE", null, relayTokenOverride)
        val ok = code in 200..299 && res.optBoolean("ok", false)
        return if (ok) true to "تم مسح نسخة الوجوه السحابية بنجاح"
        else false to res.optString("error", "تعذر مسح النسخة السحابية")
    }

    fun sendPrimaryPulsarHeartbeatSync(
        cfg: ServerConfig,
        pulsarConnected: Boolean,
        relayTokenOverride: String = ""
    ): Boolean {
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank() || ServerConfig.isLoopbackUrl(targetUrl)) {
            return false
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val payload = JSONObject().put("pulsar_connected", pulsarConnected)
        return runCatching {
            requestJsonSync(targetCfg, "/api/fcm/primary-heartbeat", "POST", payload).optBoolean("ok", false)
        }.getOrDefault(false)
    }

    fun triggerServerFcmTestWakeSync(
        cfg: ServerConfig,
        relayTokenOverride: String = ""
    ): Pair<Boolean, String> {
        val (targetUrl, authToken) = resolveRelayTarget(cfg, relayTokenOverride)
        if (targetUrl.isBlank() || authToken.isBlank()) {
            return false to "أضف رابط الوسيط السحابي ورمز الوصول أولاً"
        }
        if (ServerConfig.isLoopbackUrl(targetUrl)) {
            return false to "أدخل رابط الوسيط السحابي أو عنوان خادم المنزل على الشبكة"
        }
        val targetCfg = cfg.copy(serverUrl = targetUrl, apiToken = authToken)
        val res = requestJsonSync(targetCfg, "/api/fcm/test", "POST", JSONObject())
        val ok = res.optBoolean("ok", false)
        val rawMsg = res.optString("message", "").ifBlank { res.optString("error", "") }.trim()
        val delivered = res.optInt("delivered", 0)
        val msg = when {
            ok && delivered > 0 -> "تم إرسال إيقاظ مشفّر حقيقي إلى $delivered جهاز"
            ok -> "تم إرسال الاختبار بنجاح"
            rawMsg.any { it in '\u0600'..'\u06FF' } && rawMsg.length <= 100 -> rawMsg
            else -> "تعذر الاتصال بوسيط الإشعارات — تحقق من الرابط ورمز الوصول"
        }
        return ok to msg
    }

    fun requestJsonSync(cfg: ServerConfig, path: String, method: String = "GET", body: JSONObject? = null): JSONObject {
        var conn: HttpURLConnection? = null
        return try {
            conn = openConn(cfg, path, method)
            if (body != null && (method == "POST" || method == "PUT")) {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            } else if (method == "POST") {
                conn.outputStream.use { it.write("{}".toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.let { readBoundedBytes(it, maxBytes = 4 * 1024 * 1024) }
            val text = bytes?.let { String(it, Charsets.UTF_8) } ?: "{}"
            JSONObject(text)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "تعذر الاتصال بالخادم")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun openMediaStreamConn(
        cfg: ServerConfig,
        relativeUrl: String,
        method: String = "GET",
        rangeHeader: String? = null,
        timeoutMs: Int = 8000
    ): HttpURLConnection {
        val conn = openConn(cfg, relativeUrl, method, timeoutMs)
        if (!rangeHeader.isNullOrBlank()) {
            conn.setRequestProperty("Range", rangeHeader)
        }
        return conn
    }

    /** Bounded sync fetch of a LAN snapshot/face image over TLS with Bearer auth (for rich photo notifications). */
    fun fetchMediaBytesSync(
        cfg: ServerConfig,
        relativeUrl: String,
        timeoutMs: Int = 4500,
        maxBytes: Int = 3 * 1024 * 1024
    ): ByteArray? {
        if (relativeUrl.isBlank() || !relativeUrl.startsWith("/")) return null
        val conn = runCatching { openConn(cfg, relativeUrl, "GET", timeoutMs) }.getOrNull() ?: return null
        return try {
            if (conn.responseCode !in 200..299) return null
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            conn.inputStream.use { inp ->
                while (true) {
                    val n = inp.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) return null
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun probePing(base: String, timeoutMs: Int): String? {
        return try {
            val parsed = URL("$base/api/ping")
            val conn = parsed.openConnection() as HttpURLConnection
            LanTlsTrust.configureConnection(appContext, conn, parsed.host)
            conn.requestMethod = "GET"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            try {
                if (conn.responseCode == 200) {
                    val txt = conn.inputStream.bufferedReader().use { it.readText() }
                    if (txt.contains("SmartDoorCam")) base else null
                } else null
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun localPrivateIpv4Prefixes(): List<String> {
        val out = LinkedHashSet<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (SecurityCrypto.isLoopbackOrPrivateLanHost(ip)) {
                            val parts = ip.split('.')
                            if (parts.size == 4) out.add("${parts[0]}.${parts[1]}.${parts[2]}")
                        }
                    }
                }
            }
        }
        return out.toList()
    }

    suspend fun discoverWorkingServerUrl(currentUrl: String): String? = withContext(Dispatchers.IO) {
        val quickCandidates = listOf(
            LanTlsTrust.normalizeLanServerUrl(currentUrl),
            "http://127.0.0.1:8787",
            "https://10.0.2.2:8787"
        ).filter { SecurityCrypto.isAllowedServerUrl(it) }.distinct()
        for (base in quickCandidates) {
            probePing(base, 1200)?.let { return@withContext it }
        }
        // Dynamic RFC-1918 local subnet auto-discovery over TLS 1.3 (zero hardcoded developer IPs!)
        val prefixes = localPrivateIpv4Prefixes()
        for (prefix in prefixes) {
            val hosts = (1..254).map { "https://$prefix.$it:8787" }
            for (batch in hosts.chunked(32)) {
                val found = coroutineScope {
                    batch.map { url -> async(Dispatchers.IO) { probePing(url, 450) } }
                        .awaitAll()
                        .firstOrNull { it != null }
                }
                if (found != null) return@withContext found
            }
        }
        null
    }

    suspend fun getHealth(cfg: ServerConfig): HealthStatus = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/health")
        if (!j.optBoolean("ok", false)) {
            return@withContext HealthStatus(
                ok = false, deviceOnline = false, sdFreeGb = 0.0, sdTotalGb = 0.0,
                motionSwitch = false, basicFlip = false, basicOsd = false, doorCloseEnabled = false,
                aiOnline = false, liveFramesFresh = false, suspiciousActive = false, suspiciousReason = "",
                recordingActive = false, error = j.optString("error", "غير متصل")
            )
        }
        val dev = j.optJSONObject("device")
        val ov = j.optJSONObject("overlay")
        HealthStatus(
            ok = true,
            deviceOnline = dev?.optBoolean("online", false) ?: false,
            sdFreeGb = dev?.optDouble("sd_free_gb", 0.0) ?: 0.0,
            sdTotalGb = dev?.optDouble("sd_total_gb", 0.0) ?: 0.0,
            motionSwitch = dev?.optBoolean("motion_switch", true) ?: true,
            recordSwitch = dev?.optBoolean("record_switch", true) ?: true,
            basicFlip = dev?.optBoolean("basic_flip", false) ?: false,
            basicOsd = dev?.optBoolean("basic_osd", false) ?: false,
            doorCloseEnabled = j.optBoolean("door_close_enabled", false),
            aiOnline = ov?.optBoolean("ai_online", false) ?: false,
            liveFramesFresh = j.optBoolean("live_frames_fresh", false),
            suspiciousActive = ov?.optBoolean("suspicious_active", false) ?: false,
            suspiciousReason = stripEmojis(ov?.optString("suspicious_reason", "") ?: ""),
            recordingActive = ov?.optBoolean("recording_active", false) ?: false
        )
    }

    suspend fun openDoor(cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/door/open", "POST")
        if (j.optBoolean("ok", false)) {
            true to "تم فتح الباب بنجاح"
        } else {
            false to j.optString("error", "تعذر فتح الباب")
        }
    }

    suspend fun closeDoor(cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/door/close", "POST")
        if (j.optBoolean("ok", false)) {
            true to "تم غلق الباب بنجاح"
        } else {
            false to j.optString("error", "زر الغلق غير مفعّل بعد")
        }
    }

    suspend fun toggleProperty(cfg: ServerConfig, code: String, value: Boolean): Boolean = withContext(Dispatchers.IO) {
        val j = requestJsonSync(
            cfg, "/api/device/property", "POST",
            JSONObject().put("code", code).put("value", value)
        )
        j.optBoolean("ok", false)
    }

    suspend fun restartCamera(cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/device/restart", "POST")
        if (j.optBoolean("ok", false)) {
            true to "تم إرسال أمر إعادة تشغيل الكاميرا"
        } else {
            val okFallback = toggleProperty(cfg, "device_restart", true)
            if (okFallback) true to "تم إرسال أمر إعادة تشغيل الكاميرا"
            else false to j.optString("error", "تعذر إعادة تشغيل الكاميرا")
        }
    }

    suspend fun takeSnapshot(cfg: ServerConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/snapshot", "POST")
        if (j.optBoolean("ok", false)) true to "تم التقاط اللقطة وحفظها"
        else false to j.optString("error", "فشل التقاط اللقطة")
    }

    suspend fun manualRecord(cfg: ServerConfig, seconds: Int = 15): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/record/manual", "POST", JSONObject().put("seconds", seconds))
        if (j.optBoolean("ok", false)) true to "بدأ تسجيل مقطع فيديو ($seconds ثانية)"
        else false to j.optString("error", "تعذر بدء التسجيل")
    }

    suspend fun fetchLiveFrame(cfg: ServerConfig): Bitmap? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = openConn(cfg, "/api/live.jpg?t=${System.currentTimeMillis()}", "GET", 4000)
            if (conn.responseCode == 200) {
                val bytes = readBoundedBytes(conn.inputStream, maxBytes = 5 * 1024 * 1024) ?: return@withContext null
                LocalMediaStore.decodeSampledBitmap(bytes, maxDimension = 1280)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    suspend fun fetchBitmap(cfg: ServerConfig, relativeUrl: String, maxDimension: Int = 1440): Bitmap? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = openConn(cfg, relativeUrl, "GET", 5000)
            if (conn.responseCode == 200) {
                val bytes = readBoundedBytes(conn.inputStream, maxBytes = 6 * 1024 * 1024) ?: return@withContext null
                LocalMediaStore.decodeSampledBitmap(bytes, maxDimension)
            } else null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    suspend fun getEvents(cfg: ServerConfig): List<DoorEventItem> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/events")
        val arr = j.optJSONArray("events") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    DoorEventItem(
                        id = o.optString("id"),
                        timestamp = o.optString("timestamp"),
                        kind = o.optString("kind"),
                        severity = o.optString("severity", "info"),
                        title = stripEmojis(o.optString("title")),
                        details = stripEmojis(o.optString("details")),
                        snapshotUrl = o.optString("snapshot_url").takeIf { it.isNotBlank() && it != "null" },
                        videoUrl = o.optString("video_url").takeIf { it.isNotBlank() && it != "null" }
                    )
                )
            }
        }
    }

    suspend fun deleteEvent(cfg: ServerConfig, id: String): Boolean = withContext(Dispatchers.IO) {
        requestJsonSync(cfg, "/api/events/$id", "DELETE").optBoolean("ok", false)
    }

    suspend fun deleteRecording(cfg: ServerConfig, relativeUrl: String): Boolean = withContext(Dispatchers.IO) {
        val rel = relativeUrl.removePrefix("/media/").trim('/')
        val parts = rel.split("/", limit = 2)
        if (parts.size != 2) return@withContext false
        val folder = parts[0]
        val filename = parts[1]
        if (folder != "recordings" && folder != "snapshots") return@withContext false
        if (filename.contains("..") || filename.contains("/") || filename.contains("\\")) return@withContext false
        requestJsonSync(cfg, "/api/recordings/$folder/$filename", "DELETE").optBoolean("ok", false)
    }

    suspend fun getRecordings(cfg: ServerConfig): List<RecordingItem> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/recordings")
        val arr = j.optJSONArray("recordings") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    RecordingItem(
                        filename = o.optString("filename"),
                        folder = o.optString("folder"),
                        kind = o.optString("kind", "photo"),
                        url = o.optString("url"),
                        sizeBytes = o.optLong("size_bytes", 0L),
                        modifiedAt = o.optString("modified_at"),
                        modifiedUnix = o.optLong("modified_unix", 0L)
                    )
                )
            }
        }
    }

    suspend fun getFaces(cfg: ServerConfig): List<FaceItem> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/faces")
        val arr = j.optJSONArray("faces") ?: return@withContext emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val sc = o.optInt("sample_count", 1).coerceAtLeast(1)
                add(
                    FaceItem(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        role = o.optString("role", "عائلة"),
                        createdAt = o.optString("created_at"),
                        imageUrl = o.optString("image_url"),
                        sampleCount = sc,
                        learningPercent = FaceRecognitionMath.computeFaceLearningPercent(
                            sampleCount = sc,
                            avgQuality = 55f,
                            diversityScore = if (sc > 1) 0.70f else 0f
                        )
                    )
                )
            }
        }
    }

    suspend fun enrollLiveFace(cfg: ServerConfig, name: String, role: String): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val j = requestJsonSync(
            cfg, "/api/faces", "POST",
            JSONObject().put("name", name).put("role", role)
        )
        if (j.optBoolean("ok", false)) true to "تم حفظ الوجه ($name) بنجاح"
        else false to j.optString("error", "تعذر تسجيل الوجه")
    }

    suspend fun deleteFace(cfg: ServerConfig, id: String): Boolean = withContext(Dispatchers.IO) {
        requestJsonSync(cfg, "/api/faces/$id", "DELETE").optBoolean("ok", false)
    }

    suspend fun getFullConfig(cfg: ServerConfig): JSONObject? = withContext(Dispatchers.IO) {
        val j = requestJsonSync(cfg, "/api/config")
        if (j.optBoolean("ok", false)) j.optJSONObject("config") else null
    }

    suspend fun saveFullConfig(cfg: ServerConfig, fullConfig: JSONObject): Boolean = withContext(Dispatchers.IO) {
        requestJsonSync(cfg, "/api/config", "POST", fullConfig).optBoolean("ok", false)
    }

    fun parseSchedules(fullConfig: JSONObject?): List<ScheduleItem> {
        val arr: JSONArray = fullConfig?.optJSONArray("schedules") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val daysArr = o.optJSONArray("days")
                val parsedDays = if (daysArr != null && daysArr.length() > 0) {
                    buildList {
                        for (d in 0 until daysArr.length()) {
                            val v = daysArr.optInt(d, -1)
                            if (v in 0..6) add(v)
                        }
                    }.ifEmpty { listOf(0, 1, 2, 3, 4, 5, 6) }
                } else {
                    listOf(0, 1, 2, 3, 4, 5, 6)
                }
                add(
                    ScheduleItem(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        enabled = o.optBoolean("enabled", false),
                        mode = o.optString("mode", "video"),
                        startTime = o.optString("start_time", "22:00"),
                        endTime = o.optString("end_time", "06:00"),
                        intervalSeconds = o.optInt("interval_seconds", 30),
                        retentionDays = o.optInt("retention_days", 14),
                        days = parsedDays
                    )
                )
            }
        }
    }

    fun stopWebRtcSessionSync(
        cfg: ServerConfig,
        clientId: String = "android",
        forceDisconnect: Boolean = true
    ): Boolean {
        return try {
            val res = requestJsonSync(
                cfg,
                "/api/webrtc/stop",
                "POST",
                JSONObject()
                    .put("client_id", clientId)
                    .put("force_disconnect", forceDisconnect)
            )
            res.optBoolean("ok", false)
        } catch (_: Exception) {
            false
        }
    }

    fun flushWebRtcSessionsSync(
        cfg: ServerConfig,
        skipCloudPulse: Boolean = false,
        timeoutMs: Int = 12_000
    ): JSONObject {
        val payload = JSONObject()
            .put("all", true)
            .put("force_disconnect", true)
            .put("skip_cloud_pulse", skipCloudPulse)
        return try {
            val conn = openConn(cfg, "/api/webrtc/flush", "POST", timeoutMs)
            try {
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val txt = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "{}"
                if (code == 404) {
                    // Graceful fallback for older PC server builds
                    val stopped = stopWebRtcSessionSync(cfg, clientId = "", forceDisconnect = true)
                    JSONObject().put("ok", stopped).put("local_cleared", stopped)
                } else {
                    JSONObject(txt)
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.message ?: "تعذر الاتصال بخادم الكمبيوتر")
        }
    }

    /** Blocking SSE listener loop used by AlertMonitorService */
    fun listenSseBlocking(
        cfg: ServerConfig,
        isRunning: () -> Boolean,
        onConnOpened: ((HttpURLConnection) -> Unit)? = null,
        onEvent: (JSONObject) -> Unit
    ) {
        val conn = openConn(cfg, "/api/sse", "GET", 0)
        conn.connectTimeout = 8000
        conn.readTimeout = 35000
        onConnOpened?.invoke(conn)
        try {
            if (conn.responseCode != 200) return
            BufferedReader(InputStreamReader(conn.inputStream)).use { reader ->
                while (isRunning()) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data:")) {
                        val payload = line.removePrefix("data:").trim()
                        if (payload.startsWith("{")) {
                            try {
                                onEvent(JSONObject(payload))
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
