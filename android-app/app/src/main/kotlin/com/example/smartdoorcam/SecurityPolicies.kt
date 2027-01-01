package com.example.smartdoorcam

/**
 * Pure-Kotlin, JVM-testable security validation policies for:
 * - Incoming exported Activity Intents (`MainActivity` `onCreate` / `onNewIntent`)
 * - System-protected BroadcastReceiver actions (`BootReceiver`)
 * - Log secret redaction (`LogRedactionPolicy`)
 * - WebView origin confinement & `@JavascriptInterface` payload sanitization (`WebViewBridgeSecurityPolicy`)
 */
object IntentSecurityPolicy {
    const val ACTION_CONFIRM_DOOR_OPEN = "com.example.smartdoorcam.ACTION_CONFIRM_DOOR_OPEN"
    const val ACTION_NOTIFICATION_NAV_PREFIX = "com.example.smartdoorcam.ACTION_OPEN_FROM_NOTIFICATION_"
    const val ACTION_ANSWER_DOORBELL_CALL = "com.example.smartdoorcam.ACTION_ANSWER_DOORBELL_CALL"
    const val ACTION_SHOW_DOORBELL_CALL = "com.example.smartdoorcam.ACTION_SHOW_DOORBELL_CALL"
    const val ACTION_WIDGET_HOLD_OPEN_DOOR = "com.example.smartdoorcam.ACTION_WIDGET_HOLD_OPEN_DOOR"
    private val CALL_ID_RE = Regex("^[A-Za-z0-9_-]{1,64}$")

    const val ACTION_BOOT_COMPLETED = "android.intent.action.BOOT_COMPLETED"
    const val ACTION_MY_PACKAGE_REPLACED = "android.intent.action.MY_PACKAGE_REPLACED"

    // Exact Android Intent bitmasks (pure JVM constants, zero android.* dependency)
    const val FLAG_GRANT_READ_URI_PERMISSION = 0x00000001
    const val FLAG_GRANT_WRITE_URI_PERMISSION = 0x00000002
    const val FLAG_GRANT_PERSISTABLE_URI_PERMISSION = 0x00000040
    const val FLAG_GRANT_PREFIX_URI_PERMISSION = 0x00000080
    const val FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY = 0x00100000
    const val URI_GRANT_FLAGS_MASK =
        FLAG_GRANT_READ_URI_PERMISSION or
            FLAG_GRANT_WRITE_URI_PERMISSION or
            FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
            FLAG_GRANT_PREFIX_URI_PERMISSION

    val ALLOWED_CONFIRM_REASONS: Set<String> = setOf(
        "locked",
        "cellular",
        "safe_mode",
        "app_lock"
    )

    val ALLOWED_NAV_PAGES: Set<String> = setOf(
        "LIVE",
        "EVENTS",
        "RECORDINGS",
        "SECURITY_HUB",
        "SETTINGS"
    )

    val ALLOWED_SECURITY_TABS: Set<String> = setOf(
        "FACES",
        "SCHEDULES",
        "SUSPICIOUS"
    )

    val ALLOWED_SETTINGS_TABS: Set<String> = setOf(
        "CONNECTION",
        "CLOUD",
        "DOOR",
        "POWER",
        "APPEARANCE",
        "UPDATES"
    )

    val ALLOWED_EVENTS_CATEGORIES: Set<String> = setOf(
        "all",
        "missed",
        "suspicious",
        "face_unknown",
        "face_known",
        "door",
        "media"
    )

    fun sanitizeNotificationEventsCategory(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(java.util.Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        return clean.takeIf { it in ALLOWED_EVENTS_CATEGORIES }
    }

    fun hasForbiddenUriGrantFlags(flags: Int): Boolean = (flags and URI_GRANT_FLAGS_MASK) != 0

    fun isLaunchedFromHistory(flags: Int): Boolean = (flags and FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0

    fun isProtectedBootAction(action: String?): Boolean =
        action == ACTION_BOOT_COMPLETED || action == ACTION_MY_PACKAGE_REPLACED

    /**
     * Validates an incoming door-confirmation Intent delivered to exported `MainActivity`.
     * Rejects unexpected actions, Recents history replays, forbidden URI-permission grant flags,
     * or non-allowlisted reasons.
     */
    fun validateConfirmDoorPayload(action: String?, reason: String?, flags: Int): String? {
        if (action != ACTION_CONFIRM_DOOR_OPEN) return null
        if (isLaunchedFromHistory(flags) || hasForbiddenUriGrantFlags(flags)) return null
        val normalized = reason?.trim() ?: return null
        return normalized.takeIf { it in ALLOWED_CONFIRM_REASONS }
    }

    /**
     * Validates an incoming notification-navigation Intent delivered to exported `MainActivity`.
     * Rejects unexpected actions, Recents history replays, forbidden URI-permission grant flags,
     * or unknown pages/sub-tabs.
     */
    fun validateNotificationNavPayload(
        action: String?,
        page: String?,
        securityTab: String?,
        flags: Int,
        settingsTab: String? = null
    ): Triple<String, String?, String?>? {
        if (action == null || !action.startsWith(ACTION_NOTIFICATION_NAV_PREFIX)) return null
        if (isLaunchedFromHistory(flags) || hasForbiddenUriGrantFlags(flags)) return null
        val cleanPage = page?.trim() ?: return null
        if (cleanPage !in ALLOWED_NAV_PAGES) return null
        val cleanSecTab = securityTab?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSecTab != null && cleanSecTab !in ALLOWED_SECURITY_TABS) return null
        val cleanSetTab = settingsTab?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSetTab != null && cleanSetTab !in ALLOWED_SETTINGS_TABS) return null
        return Triple(cleanPage, cleanSecTab, cleanSetTab)
    }

    fun validateWidgetHoldPayload(action: String?, flags: Int): Boolean {
        if (action != ACTION_WIDGET_HOLD_OPEN_DOOR) return false
        if (isLaunchedFromHistory(flags) || hasForbiddenUriGrantFlags(flags)) return false
        return true
    }

    fun isValidCallId(callId: String?): Boolean {
        val cleanId = callId?.trim() ?: return false
        return CALL_ID_RE.matches(cleanId)
    }

    data class ValidatedDoorbellAnswer(
        val callId: String,
        val startMicMuted: Boolean
    )

    /**
     * Validates an incoming CallStyle "Answer" Intent delivered to `MainActivity`.
     * Rejects mismatched actions, Recents history replays, forbidden URI grant flags, and malformed call IDs.
     */
    fun validateDoorbellAnswerPayload(action: String?, callId: String?, flags: Int): String? {
        if (action != ACTION_ANSWER_DOORBELL_CALL) return null
        if (isLaunchedFromHistory(flags) || hasForbiddenUriGrantFlags(flags)) return null
        val cleanId = callId?.trim() ?: return null
        return cleanId.takeIf { CALL_ID_RE.matches(it) }
    }

    /**
     * Validates an incoming doorbell "Answer" Intent and enforces privacy-by-default muted microphone entry
     * (`startMicMuted == true`) regardless of intent extra tampering.
     */
    fun validateDoorbellAnswerWithMicPolicy(
        action: String?,
        callId: String?,
        flags: Int,
        startMicMutedExtra: Boolean? = null
    ): ValidatedDoorbellAnswer? {
        val validId = validateDoorbellAnswerPayload(action, callId, flags) ?: return null
        return ValidatedDoorbellAnswer(
            callId = validId,
            startMicMuted = DoorbellCallEngine.resolvePostAnswerMicMuted(startMicMutedExtra)
        )
    }

    /**
     * Validates an incoming Full-Screen / Content Intent delivered to non-exported `DoorbellCallActivity`.
     */
    fun validateDoorbellShowPayload(action: String?, callId: String?, flags: Int): String? {
        if (action != ACTION_SHOW_DOORBELL_CALL) return null
        if (isLaunchedFromHistory(flags) || hasForbiddenUriGrantFlags(flags)) return null
        val cleanId = callId?.trim() ?: return null
        return cleanId.takeIf { CALL_ID_RE.matches(it) }
    }
}

/**
 * Pure JVM-testable log sanitization policy ensuring secrets, bearer/basic auth tokens,
 * JSON-quoted credentials, PIN bundles, private LAN IPs, and email addresses are never
 * emitted to Android `logcat`. Pre-bounds input length to prevent regex backtracking DoS.
 */
object LogRedactionPolicy {
    private val AUTH_HEADER_RE = Regex("""(?i)\b((?:Bearer|Basic)\s+)[A-Za-z0-9._~+/=-]{6,}""")
    private val QUERY_SECRET_RE = Regex(
        """(?i)([?&](?:token|access_token|refresh_token|access_secret|access_id|secret|credential|pin|password|auth|sign)=)[^&\s"'<>]+"""
    )
    private val KV_SECRET_RE = Regex(
        """(?i)(["']?\b(?:access_secret|access_id|access_token|refresh_token|api_token|token|secret|credential|password|pin|sdc_session|sign)\b["']?\s*[:=]\s*["']?)[^\s"',}&;]+(["']?)"""
    )
    private val BUNDLE_RE = Regex("""\b(SDC[12]|SDCF[123]):[A-Za-z0-9+/=_-]{8,}""")
    private val EMAIL_RE = Regex("""[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9.-]{1,128}\.[A-Za-z]{2,12}""")
    private val PRIVATE_IP_RE = Regex("""\b(?:192\.168\.\d{1,3}\.\d{1,3}|10\.\d{1,3}\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})\b""")
    private val LONG_HEX_RE = Regex("""\b[0-9a-fA-F]{24,}\b""")

    fun redact(raw: String?, maxLen: Int = 240): String {
        if (raw.isNullOrBlank()) return ""
        val cap = maxOf(maxLen * 4, 2048)
        var out = if (raw.length > cap) raw.take(cap) else raw
        out = AUTH_HEADER_RE.replace(out, "$1[REDACTED]")
        out = QUERY_SECRET_RE.replace(out, "$1[REDACTED]")
        out = KV_SECRET_RE.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[2]}" }
        out = BUNDLE_RE.replace(out) { m -> "${m.groupValues[1]}:[REDACTED]" }
        out = EMAIL_RE.replace(out, "[REDACTED_EMAIL]")
        out = PRIVATE_IP_RE.replace(out, "[REDACTED_LAN_IP]")
        out = LONG_HEX_RE.replace(out, "[REDACTED_HEX]")
        return if (out.length > maxLen) out.take(maxLen) + "..." else out
    }
}

/**
 * Pure JVM-testable, zero-DNS WebView origin-confinement & `@JavascriptInterface` payload sanitization policy:
 * - Restricts WebView navigations, subresources/iframes, document callbacks, and mic permission requests
 *   strictly to the single exact trusted origin (`http://127.0.0.1:<port>` loopback bridge or configured `https://` PC server).
 * - Serves the app-authored live player HTML as a same-origin virtual main-frame document (`/__sdc_player_<nonce>.html`)
 *   via `shouldInterceptRequest` so `data:` URLs remain 100% blocked and `WebView.getUrl()` stays strictly on `trustedOrigin`.
 * - Rejects `userInfo@host` authority confusion, public `http://` hosts, `file://`, `content://`, `intent://`,
 *   `javascript:`, `data:`, `blob:`, and web-initiated `about:blank`.
 * - Enforces strict allowlists, length limits, control-char stripping, and numeric bounds on every
 *   `@JavascriptInterface` parameter crossing from JavaScript into Kotlin.
 */
enum class WebViewInterceptDecision {
    SERVE_VIRTUAL_PLAYER_HTML,
    EMPTY_204,
    PASS_THROUGH_TRUSTED_ORIGIN,
    BLOCK_403
}

object WebViewBridgeSecurityPolicy {
    const val MAX_STATE_JSON_CHARS = 16_384
    const val MAX_ACTION_MESSAGE_CHARS = 160
    const val MAX_SHORT_TEXT_CHARS = 120
    const val VIRTUAL_PLAYER_PATH_PREFIX = "/__sdc_player_"
    const val VIRTUAL_PLAYER_PATH_SUFFIX = ".html"
    private val VIRTUAL_NONCE_RE = Regex("^[0-9a-f]{16,64}$")

    val ALLOWED_ACTION_KINDS: Set<String> = setOf(
        "quality_changed",
        "talk_on",
        "talk_off",
        "talk_err",
        "snapshot_ok",
        "snapshot_err",
        "record_started",
        "record_saved",
        "record_ok",
        "record_err"
    )

    val ALLOWED_LEVELS: Set<String> = setOf("ok", "warn", "err", "error", "info")
    val ALLOWED_MODES: Set<String> = setOf("webrtc", "mjpeg")

    private fun isLoopbackLiteral(host: String): Boolean {
        val h = host.trim().lowercase()
        return h == "127.0.0.1" || h == "localhost" || h == "::1" || h == "[::1]"
    }

    /** Zero-DNS pure syntax origin normalizer; strictly rejects `userInfo@host` authority tricks. */
    fun extractNormalizedOrigin(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return try {
            val uri = java.net.URI(rawUrl.trim())
            if (uri.rawUserInfo != null) return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
            if (host.contains('@')) return null
            val port = when {
                uri.port in 1..65535 -> uri.port
                uri.port == -1 && scheme == "https" -> 443
                uri.port == -1 && scheme == "http" -> 80
                else -> return null
            }
            "$scheme://$host:$port"
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Zero-DNS trust check for the configured WebView bridge base URL:
     * - `http://` is permitted ONLY on loopback (`127.0.0.1` / `localhost` / `[::1]`).
     * - `https://` is permitted for valid hosts without `userInfo`.
     * Never performs `InetAddress.getByName` (safe on Main Thread & WebView IO thread).
     */
    fun isTrustedBridgeBaseUrl(expectedBaseUrl: String?): Boolean {
        val norm = extractNormalizedOrigin(expectedBaseUrl) ?: return false
        val uri = java.net.URI(norm)
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return when (scheme) {
            "http" -> isLoopbackLiteral(host)
            "https" -> host.isNotBlank()
            else -> false
        }
    }

    /** Computes and returns the trusted normalized origin once at WebView mount time, or null if untrusted. */
    fun extractTrustedOrigin(expectedBaseUrl: String?): String? =
        if (isTrustedBridgeBaseUrl(expectedBaseUrl)) extractNormalizedOrigin(expectedBaseUrl) else null

    /**
     * Builds the Chromium-canonical same-origin virtual player document URL (`/__sdc_player_<nonce>.html`)
     * served directly from memory in `WebViewClient.shouldInterceptRequest`.
     * Eliminates `loadDataWithBaseURL`'s synthetic `data:text/html;charset=utf-8;base64,...` navigation so
     * `data:` URLs stay 100% blocked while `WebView.getUrl()`, `window.location.origin`, and secure-context APIs
     * remain bound to the exact trusted origin.
     */
    fun buildVirtualPlayerDocumentUrl(expectedBaseUrl: String?, nonceHex: String): String? {
        val normOrigin = extractTrustedOrigin(expectedBaseUrl) ?: return null
        val cleanNonce = nonceHex.trim().lowercase()
        if (!VIRTUAL_NONCE_RE.matches(cleanNonce)) return null
        val uri = runCatching { java.net.URI(normOrigin) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port
        val authority = if ((scheme == "https" && port == 443) || (scheme == "http" && port == 80)) {
            host
        } else {
            "$host:$port"
        }
        return "$scheme://$authority$VIRTUAL_PLAYER_PATH_PREFIX$cleanNonce$VIRTUAL_PLAYER_PATH_SUFFIX"
    }

    /**
     * Authoritative pure-JVM decision function for `WebViewClient.shouldInterceptRequest`:
     * - Serves the in-memory player HTML strictly for main-frame, non-gesture, non-redirect `GET` requests
     *   to the exact virtual player URL.
     * - Returns `EMPTY_204` for subresource/redirect/gesture/query hits on the virtual player URL (e.g. `img.src = ''`) and `/favicon.ico`.
     * - Blocks ANY other main-frame document load (even on `trustedOrigin`) with `BLOCK_403` so non-player pages
     *   can never mount beside `AndroidBridge`.
     * - Passes through same-origin subresource `/api/...` and `/media/...` requests (`isForMainFrame == false`) to the trusted bridge/PC server.
     * - Blocks all `data:`, `blob:`, `file://`, `content://`, `about:blank`, `userInfo@host`, and cross-origin requests with 403.
     */
    fun evaluateInterceptRequest(
        requestUrl: String?,
        expectedBaseUrl: String,
        virtualPlayerDocumentUrl: String?,
        isForMainFrame: Boolean,
        hasGesture: Boolean,
        method: String?,
        isRedirect: Boolean = false
    ): WebViewInterceptDecision {
        val trustedOrigin = extractTrustedOrigin(expectedBaseUrl) ?: return WebViewInterceptDecision.BLOCK_403
        val reqOrigin = extractNormalizedOrigin(requestUrl) ?: return WebViewInterceptDecision.BLOCK_403
        if (reqOrigin != trustedOrigin) return WebViewInterceptDecision.BLOCK_403

        val reqUri = runCatching { java.net.URI(requestUrl!!.trim()) }.getOrNull()
            ?: return WebViewInterceptDecision.BLOCK_403
        val reqPath = reqUri.rawPath.orEmpty()

        if (!virtualPlayerDocumentUrl.isNullOrBlank()) {
            val docOrigin = extractNormalizedOrigin(virtualPlayerDocumentUrl)
            val docPath = runCatching { java.net.URI(virtualPlayerDocumentUrl.trim()).rawPath }.getOrNull()
            if (docOrigin == trustedOrigin && !docPath.isNullOrBlank() && reqPath == docPath) {
                return if (
                    isForMainFrame &&
                    !hasGesture &&
                    !isRedirect &&
                    method.equals("GET", ignoreCase = true) &&
                    reqUri.rawQuery == null &&
                    reqUri.rawFragment == null
                ) {
                    WebViewInterceptDecision.SERVE_VIRTUAL_PLAYER_HTML
                } else {
                    WebViewInterceptDecision.EMPTY_204
                }
            }
        }

        // Never allow any non-player main-frame document to load inside this WebView (even on trustedOrigin)
        if (isForMainFrame) {
            return WebViewInterceptDecision.BLOCK_403
        }

        if (reqPath == "/favicon.ico") {
            return WebViewInterceptDecision.EMPTY_204
        }

        return WebViewInterceptDecision.PASS_THROUGH_TRUSTED_ORIGIN
    }

    /** Pins `@JavascriptInterface` caller verification strictly to the active virtual player document on `trustedOrigin`. */
    fun isAllowedVirtualDocumentUrl(
        docUrl: String?,
        expectedDocumentUrl: String?,
        expectedBaseUrl: String
    ): Boolean {
        if (docUrl.isNullOrBlank() || expectedDocumentUrl.isNullOrBlank()) return false
        val trustedOrigin = extractTrustedOrigin(expectedBaseUrl) ?: return false
        if (extractNormalizedOrigin(docUrl) != trustedOrigin) return false
        if (extractNormalizedOrigin(expectedDocumentUrl) != trustedOrigin) return false
        val actualUri = runCatching { java.net.URI(docUrl.trim()) }.getOrNull() ?: return false
        val expectedUri = runCatching { java.net.URI(expectedDocumentUrl.trim()) }.getOrNull() ?: return false
        val expectedPath = expectedUri.rawPath?.takeIf { it.isNotBlank() } ?: return false
        return actualUri.rawPath == expectedPath &&
            actualUri.rawQuery == null &&
            actualUri.rawFragment == null
    }

    /** Strictly allows web-initiated navigation ONLY to the exact trusted origin (no `about:blank`, `file://`, `javascript:`, or cross-origin). */
    fun isAllowedNavigationUrl(targetUrl: String?, expectedBaseUrl: String): Boolean {
        val expected = extractTrustedOrigin(expectedBaseUrl) ?: return false
        val actual = extractNormalizedOrigin(targetUrl) ?: return false
        return actual == expected
    }

    /** Strictly allows subresource fetches ONLY for the exact trusted origin (blocks third-party frames, `data:`, `blob:`, `file://`, `content://`). */
    fun isAllowedSubresourceUrl(requestUrl: String?, expectedBaseUrl: String): Boolean {
        val expected = extractTrustedOrigin(expectedBaseUrl) ?: return false
        val actual = extractNormalizedOrigin(requestUrl) ?: return false
        return actual == expected
    }

    /** Grants WebView `onPermissionRequest` (mic) ONLY to the exact trusted origin. */
    fun isAllowedPermissionOrigin(originUrl: String?, expectedBaseUrl: String): Boolean {
        val expected = extractTrustedOrigin(expectedBaseUrl) ?: return false
        val actual = extractNormalizedOrigin(originUrl) ?: return false
        return actual == expected
    }

    /** Validates the current WebView document URL inside `@JavascriptInterface` callbacks (exact origin match only). */
    fun isAllowedDocumentUrl(docUrl: String?, expectedBaseUrl: String): Boolean {
        val expected = extractTrustedOrigin(expectedBaseUrl) ?: return false
        val actual = extractNormalizedOrigin(docUrl) ?: return false
        return actual == expected
    }

    /** Escapes JSON before injecting inside an inline `<script>` tag to prevent `</script>`, `<!--`, and JS line-separator breakout. */
    fun escapeInlineScriptJson(rawJson: String): String =
        rawJson
            .replace("</", "<\\/")
            .replace("<!--", "<\\!--")
            .replace("\u2028", "\\u2028")
            .replace("\u2029", "\\u2029")

    fun isWithinStateJsonLimit(rawJson: String?): Boolean =
        !rawJson.isNullOrBlank() && rawJson.length <= MAX_STATE_JSON_CHARS

    fun sanitizeActionKind(rawKind: String?): String? {
        val clean = rawKind?.trim()?.lowercase() ?: return null
        return clean.takeIf { it in ALLOWED_ACTION_KINDS }
    }

    fun sanitizeActionMessage(rawMessage: String?): String =
        sanitizeShortText(rawMessage, MAX_ACTION_MESSAGE_CHARS)

    fun sanitizeShortText(raw: String?, maxLen: Int = MAX_SHORT_TEXT_CHARS): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(minOf(raw.length, maxLen))
        var prevSpace = false
        for (ch in raw) {
            if (sb.length >= maxLen) break
            if (ch == '\r' || ch == '\n' || ch == '\t' || ch == ' ') {
                if (sb.isNotEmpty() && !prevSpace) {
                    sb.append(' ')
                    prevSpace = true
                }
            } else if (!Character.isISOControl(ch)) {
                sb.append(ch)
                prevSpace = false
            }
        }
        return sb.toString().trim()
    }

    fun sanitizeLevel(raw: String?): String {
        val clean = raw?.trim()?.lowercase() ?: return "warn"
        return if (clean in ALLOWED_LEVELS) clean else "warn"
    }

    fun sanitizeMode(raw: String?, fallback: String): String {
        val clean = raw?.trim()?.lowercase()
        return if (clean != null && clean in ALLOWED_MODES) clean else fallback
    }
}
