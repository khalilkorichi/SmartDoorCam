package com.example.smartdoorcam

import java.net.URI
import java.util.Locale

/**
 * Pure-Kotlin, zero-Android-dependency Semantic Versioning & GitHub Releases update engine.
 * 100% JVM-testable without Android stubs or `org.json` mocking.
 */
data class SemVer(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val preRelease: String? = null
) : Comparable<SemVer> {

    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)

        val aPre = preRelease
        val bPre = other.preRelease
        if (aPre == null && bPre == null) return 0
        if (aPre == null) return 1   // Stable > pre-release
        if (bPre == null) return -1  // Pre-release < stable

        val aParts = aPre.split('.')
        val bParts = bPre.split('.')
        val maxLen = maxOf(aParts.size, bParts.size)
        for (i in 0 until maxLen) {
            val ap = aParts.getOrNull(i) ?: return -1
            val bp = bParts.getOrNull(i) ?: return 1
            val an = ap.toLongOrNull()
            val bn = bp.toLongOrNull()
            val cmp = when {
                an != null && bn != null -> an.compareTo(bn)
                an != null -> -1 // Numeric identifiers have lower precedence than non-numeric per SemVer 2.0
                bn != null -> 1
                else -> ap.compareTo(bp)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    override fun toString(): String =
        if (preRelease.isNullOrBlank()) "$major.$minor.$patch" else "$major.$minor.$patch-$preRelease"

    companion object {
        private val SEMVER_RE = Regex(
            """^[vV]?(\d+)(?:\.(\d+))?(?:\.(\d+))?(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$"""
        )

        fun parseOrNull(raw: String?): SemVer? {
            val cleaned = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val m = SEMVER_RE.matchEntire(cleaned) ?: return null
            val maj = m.groupValues[1].toIntOrNull() ?: return null
            val min = m.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return null
            val pat = m.groupValues[3].ifEmpty { "0" }.toIntOrNull() ?: return null
            val pre = m.groupValues[4].trim().takeIf { it.isNotEmpty() }
            return SemVer(maj, min, pat, pre)
        }
    }
}

data class ReleaseAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val contentType: String = "",
    val digestSha256: String? = null
)

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val releaseName: String,
    val publishedAtIso: String,
    val htmlUrl: String,
    val changelogItems: List<String>,
    val rawNotes: String,
    val selectedAsset: ReleaseAsset?,
    val checksumAssetUrl: String?,
    val expectedSha256: String?
)

object AppUpdateEngine {
    val ALLOWED_GITHUB_HOSTS: Set<String> = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
        "github-releases.githubusercontent.com"
    )

    private val SHA256_HEX_RE = Regex("""^[0-9a-fA-F]{64}$""")
    private val EMOJI_STRIP_RE = Regex("""[\uD83C-\uDBFF][\uDC00-\uDFFF]|[\u2600-\u27BF]|\uFE0F""")
    private val CHECKSUM_FILE_RE = Regex("""(?i)(checksums?|sha256sums?)(\.txt)?$""")

    /** Strictly permits standard HTTPS (port 443) URLs targeting official GitHub release hosts with zero `userInfo@host` tricks. */
    fun isAllowedGitHubDownloadUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        return try {
            val uri = URI(rawUrl.trim())
            if (uri.rawUserInfo != null) return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            if (scheme != "https") return false
            if (uri.port != -1 && uri.port != 443) return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            if (host.contains('@')) return false
            host in ALLOWED_GITHUB_HOSTS
        } catch (_: Exception) {
            false
        }
    }

    /** Returns true strictly when `remoteTag` parses as a newer SemVer than `currentVersion`. */
    fun isNewerVersion(remoteTag: String?, currentVersion: String?): Boolean {
        val remote = SemVer.parseOrNull(remoteTag) ?: return false
        val current = SemVer.parseOrNull(currentVersion) ?: return false
        return remote > current
    }

    fun normalizeVersionLabel(tagOrVersion: String): String {
        val parsed = SemVer.parseOrNull(tagOrVersion)
        return if (parsed != null) "v$parsed" else tagOrVersion.trim()
    }

    /**
     * Selects the most compatible `.apk` asset for the device's `Build.SUPPORTED_ABIS`:
     * 1. Matches each supported ABI in priority order (`arm64-v8a` -> `armeabi-v7a` -> `x86_64` -> `x86`),
     *    checking exact ABI tokens first before short aliases.
     * 2. Falls back to `universal` or generic non-ABI `.apk` (e.g. `app-release.apk`).
     * 3. Never picks an ABI-specific APK incompatible with the device.
     */
    fun selectBestApkAsset(assets: List<ReleaseAsset>, supportedAbis: List<String>): ReleaseAsset? {
        val validApks = assets.filter { asset ->
            asset.name.lowercase(Locale.ROOT).endsWith(".apk") &&
                isAllowedGitHubDownloadUrl(asset.downloadUrl)
        }
        if (validApks.isEmpty()) return null

        val normalizedAbis = supportedAbis.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
        for (abi in normalizedAbis) {
            for (tok in abiMatchTokens(abi)) {
                val matched = validApks.firstOrNull { apk ->
                    val lower = apk.name.lowercase(Locale.ROOT)
                    if (abi == "x86" && (lower.contains("x86_64") || lower.contains("x86-64"))) {
                        false
                    } else {
                        lower.contains(tok)
                    }
                }
                if (matched != null) return matched
            }
        }

        return validApks.firstOrNull { apk ->
            val lower = apk.name.lowercase(Locale.ROOT)
            lower.contains("universal") || !hasAnyKnownAbiTag(lower)
        }
    }

    private fun abiMatchTokens(abi: String): List<String> = when (abi) {
        "arm64-v8a" -> listOf("arm64-v8a", "arm64", "aarch64")
        "armeabi-v7a" -> listOf("armeabi-v7a", "armv7a", "armv7", "armeabi")
        "x86_64" -> listOf("x86_64", "x86-64", "x64", "amd64")
        "x86" -> listOf("-x86-", "_x86_", "-x86.", "_x86.")
        else -> listOf(abi)
    }

    private fun hasAnyKnownAbiTag(lowerName: String): Boolean {
        val markers = listOf(
            "arm64-v8a", "arm64", "aarch64",
            "armeabi-v7a", "armv7a", "armv7", "armeabi",
            "x86_64", "x86-64", "x64", "amd64",
            "-x86-", "_x86_", "-x86.", "_x86."
        )
        return markers.any { lowerName.contains(it) }
    }

    /** Extracts a 64-char lowercase SHA-256 hex digest from GitHub asset `digest` field (`sha256:<hex>`). */
    fun parseAssetDigestField(rawDigest: String?): String? {
        val clean = rawDigest?.trim() ?: return null
        val hex = clean.removePrefix("sha256:").removePrefix("SHA256:").trim()
        return hex.lowercase(Locale.ROOT).takeIf { SHA256_HEX_RE.matches(it) }
    }

    /**
     * Extracts the SHA-256 hex digest matching the exact `assetName` (delimiter-bounded to prevent
     * substring collisions such as `app.apk` matching `my-app.apk`) from `checksums.txt` or release notes.
     */
    fun extractSha256ForAsset(text: String?, assetName: String): String? {
        if (text.isNullOrBlank() || assetName.isBlank()) return null
        val escapedName = Regex.escape(assetName.trim())
        val nameBoundaryRe = Regex("""(?i)(?:^|[\s*/:(])$escapedName(?:$|[\s):])""")
        val hexRe = Regex("""\b([0-9a-fA-F]{64})\b""")
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (nameBoundaryRe.containsMatchIn(line)) {
                val match = hexRe.find(line)
                if (match != null) {
                    return match.groupValues[1].lowercase(Locale.ROOT)
                }
            }
        }
        return null
    }

    /** Formats Markdown release body into clean, emoji-free bullet items suitable for RTL Arabic UI. */
    fun parseChangelogBullets(body: String?, maxItems: Int = 20): List<String> {
        if (body.isNullOrBlank()) return emptyList()
        val out = mutableListOf<String>()
        var inCodeFence = false
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("```")) {
                inCodeFence = !inCodeFence
                continue
            }
            if (inCodeFence || line.isEmpty()) continue
            if (line.startsWith("#")) continue
            if (Regex("""^[0-9a-fA-F]{64}\b""").containsMatchIn(line)) continue
            if (line.lowercase(Locale.ROOT).startsWith("sha256") || line.lowercase(Locale.ROOT).startsWith("sha-256")) continue

            val stripped = line
                .removePrefix("- ")
                .removePrefix("* ")
                .removePrefix("• ")
                .replace(Regex("""^\d+[.)]\s+"""), "")
                .replace("**", "")
                .replace("__", "")
                .replace("`", "")
                .replace(EMOJI_STRIP_RE, "")
                .replace(Regex("""\s+"""), " ")
                .trim()
            if (stripped.length >= 3) {
                out.add(stripped)
                if (out.size >= maxItems) break
            }
        }
        return out
    }

    /** Formats ISO-8601 GitHub `published_at` (`2026-12-08T03:00:00Z`) to clean `YYYY-MM-DD`. */
    fun formatPublishedDate(publishedAtIso: String?): String {
        val clean = publishedAtIso?.trim().orEmpty()
        return if (clean.length >= 10 && clean[4] == '-' && clean[7] == '-') clean.substring(0, 10) else clean
    }

    /**
     * Parses a GitHub Releases `/releases/latest` JSON payload purely in Kotlin (zero `org.json` dependency).
     * Rejects draft and prerelease responses unless `allowPreRelease = true`.
     */
    @Suppress("UNCHECKED_CAST")
    fun parseGitHubReleaseJson(
        jsonText: String,
        supportedAbis: List<String>,
        allowPreRelease: Boolean = false
    ): ReleaseInfo? {
        val root = SimpleJsonParser.parse(jsonText) as? Map<String, Any?> ?: return null
        val isDraft = root["draft"] as? Boolean ?: false
        val isPre = root["prerelease"] as? Boolean ?: false
        if (isDraft || (isPre && !allowPreRelease)) return null

        val tagName = (root["tag_name"] as? String)?.trim().orEmpty()
        if (tagName.isEmpty()) return null
        val parsedVer = SemVer.parseOrNull(tagName)
        val versionName = parsedVer?.toString() ?: tagName.removePrefix("v").removePrefix("V")
        val releaseNameRaw = (root["name"] as? String)?.trim().orEmpty()
        val releaseName = releaseNameRaw
            .replace(EMOJI_STRIP_RE, "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifEmpty { "الإصدار v$versionName" }
        val publishedAt = (root["published_at"] as? String)?.trim().orEmpty()
        val htmlUrlRaw = (root["html_url"] as? String)?.trim().orEmpty()
        val htmlUrl = if (isAllowedGitHubDownloadUrl(htmlUrlRaw)) htmlUrlRaw else ""
        val body = (root["body"] as? String).orEmpty()

        val rawAssets = root["assets"] as? List<Any?> ?: emptyList()
        val assets = rawAssets.mapNotNull { item ->
            val obj = item as? Map<String, Any?> ?: return@mapNotNull null
            val name = (obj["name"] as? String)?.trim().orEmpty()
            val url = (obj["browser_download_url"] as? String)?.trim().orEmpty()
            val size = (obj["size"] as? Number)?.toLong()?.coerceAtLeast(0L) ?: 0L
            val ct = (obj["content_type"] as? String)?.trim().orEmpty()
            val digest = parseAssetDigestField(obj["digest"] as? String)
            if (name.isEmpty() || url.isEmpty()) null else ReleaseAsset(name, url, size, ct, digest)
        }

        val selectedApk = selectBestApkAsset(assets, supportedAbis)
        val checksumAsset = assets.firstOrNull { a ->
            CHECKSUM_FILE_RE.containsMatchIn(a.name) && isAllowedGitHubDownloadUrl(a.downloadUrl)
        }
        val expectedSha = selectedApk?.digestSha256
            ?: selectedApk?.let { extractSha256ForAsset(body, it.name) }

        return ReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            releaseName = releaseName,
            publishedAtIso = publishedAt,
            htmlUrl = htmlUrl,
            changelogItems = parseChangelogBullets(body),
            rawNotes = body,
            selectedAsset = selectedApk,
            checksumAssetUrl = checksumAsset?.downloadUrl,
            expectedSha256 = expectedSha
        )
    }

    /** Smooth Exponential Moving Average for download speed (bytes/sec). */
    fun computeEmaSpeed(prevEma: Double, instantBytesPerSec: Double, alpha: Double = 0.25): Double {
        if (!instantBytesPerSec.isFinite() || instantBytesPerSec < 0.0) return prevEma.coerceAtLeast(0.0)
        if (prevEma <= 0.0) return instantBytesPerSec
        return (alpha * instantBytesPerSec) + ((1.0 - alpha) * prevEma)
    }

    /** Constant-time SHA-256 verification. Returns true if expectedSha256 is null/blank (optional) or matches exact digest. */
    fun verifySha256Hex(actualHex: String, expectedHex: String?): Boolean {
        val exp = expectedHex?.trim()?.lowercase(Locale.ROOT)
        if (exp.isNullOrEmpty()) return true
        val act = actualHex.trim().lowercase(Locale.ROOT)
        if (!SHA256_HEX_RE.matches(exp) || !SHA256_HEX_RE.matches(act)) return false
        return SecurityCrypto.constantTimeEquals(act, exp)
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun formatSpeedArabic(bytesPerSec: Double): String {
        val safe = if (bytesPerSec.isFinite() && bytesPerSec > 0.0) bytesPerSec else 0.0
        return when {
            safe >= 1024.0 * 1024.0 -> String.format(Locale.US, "%.1f MB/ث", safe / (1024.0 * 1024.0))
            safe >= 1024.0 -> String.format(Locale.US, "%.0f KB/ث", safe / 1024.0)
            else -> String.format(Locale.US, "%.0f B/ث", safe)
        }
    }

    fun formatEtaArabic(remainingBytes: Long, bytesPerSec: Double): String {
        if (remainingBytes <= 0L) return "أقل من ثانية"
        if (!bytesPerSec.isFinite() || bytesPerSec < 128.0) return "جاري الحساب..."
        val sec = (remainingBytes / bytesPerSec).toLong().coerceAtLeast(1L)
        return when {
            sec < 60L -> "$sec ثانية"
            sec < 3600L -> {
                val m = sec / 60L
                val s = sec % 60L
                if (s > 0L) "$m د $s ث" else "$m دقيقة"
            }
            else -> {
                val h = sec / 3600L
                val m = (sec % 3600L) / 60L
                "$h س $m د"
            }
        }
    }
}

/** Strict RFC-8259 JSON parser using an explicit error sentinel so malformed JSON NEVER silently succeeds as null. */
internal object SimpleJsonParser {
    private const val MAX_DEPTH = 32
    private val PARSE_ERROR = Any()

    fun parse(input: String): Any? {
        val state = State(input)
        val value = parseValue(state, 0)
        if (value === PARSE_ERROR) return null
        skipWs(state)
        return if (state.pos == state.src.length) value else null
    }

    private class State(val src: String, var pos: Int = 0)

    private fun skipWs(s: State) {
        while (s.pos < s.src.length) {
            when (s.src[s.pos]) {
                ' ', '\t', '\r', '\n' -> s.pos++
                else -> return
            }
        }
    }

    private fun parseValue(s: State, depth: Int): Any? {
        if (depth > MAX_DEPTH) return PARSE_ERROR
        skipWs(s)
        if (s.pos >= s.src.length) return PARSE_ERROR
        return when (s.src[s.pos]) {
            '{' -> parseObject(s, depth + 1)
            '[' -> parseArray(s, depth + 1)
            '"' -> parseString(s) ?: PARSE_ERROR
            't' -> if (s.src.startsWith("true", s.pos)) { s.pos += 4; true } else PARSE_ERROR
            'f' -> if (s.src.startsWith("false", s.pos)) { s.pos += 5; false } else PARSE_ERROR
            'n' -> if (s.src.startsWith("null", s.pos)) { s.pos += 4; null } else PARSE_ERROR
            '-', in '0'..'9' -> parseNumber(s) ?: PARSE_ERROR
            else -> PARSE_ERROR
        }
    }

    private fun parseObject(s: State, depth: Int): Any {
        s.pos++ // '{'
        val map = LinkedHashMap<String, Any?>()
        skipWs(s)
        if (s.pos < s.src.length && s.src[s.pos] == '}') {
            s.pos++
            return map
        }
        while (s.pos < s.src.length) {
            skipWs(s)
            if (s.pos >= s.src.length || s.src[s.pos] != '"') return PARSE_ERROR
            val key = parseString(s) ?: return PARSE_ERROR
            skipWs(s)
            if (s.pos >= s.src.length || s.src[s.pos] != ':') return PARSE_ERROR
            s.pos++
            val value = parseValue(s, depth)
            if (value === PARSE_ERROR) return PARSE_ERROR
            map[key] = value
            skipWs(s)
            if (s.pos >= s.src.length) return PARSE_ERROR
            when (s.src[s.pos]) {
                ',' -> s.pos++
                '}' -> { s.pos++; return map }
                else -> return PARSE_ERROR
            }
        }
        return PARSE_ERROR
    }

    private fun parseArray(s: State, depth: Int): Any {
        s.pos++ // '['
        val list = ArrayList<Any?>()
        skipWs(s)
        if (s.pos < s.src.length && s.src[s.pos] == ']') {
            s.pos++
            return list
        }
        while (s.pos < s.src.length) {
            val value = parseValue(s, depth)
            if (value === PARSE_ERROR) return PARSE_ERROR
            list.add(value)
            skipWs(s)
            if (s.pos >= s.src.length) return PARSE_ERROR
            when (s.src[s.pos]) {
                ',' -> s.pos++
                ']' -> { s.pos++; return list }
                else -> return PARSE_ERROR
            }
        }
        return PARSE_ERROR
    }

    private fun parseString(s: State): String? {
        s.pos++ // '"'
        val sb = StringBuilder()
        while (s.pos < s.src.length) {
            val ch = s.src[s.pos++]
            when (ch) {
                '"' -> return sb.toString()
                '\\' -> {
                    if (s.pos >= s.src.length) return null
                    when (val esc = s.src[s.pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (s.pos + 4 > s.src.length) return null
                            val hex = s.src.substring(s.pos, s.pos + 4)
                            val code = hex.toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            s.pos += 4
                        }
                        else -> return null
                    }
                }
                else -> if (ch.code < 0x20) return null else sb.append(ch)
            }
        }
        return null
    }

    private fun parseNumber(s: State): Number? {
        val start = s.pos
        if (s.src[s.pos] == '-') s.pos++
        val digitsStart = s.pos
        while (s.pos < s.src.length && s.src[s.pos] in '0'..'9') s.pos++
        if (s.pos == digitsStart) return null // Reject bare "-"
        var isFloat = false
        if (s.pos < s.src.length && s.src[s.pos] == '.') {
            isFloat = true
            s.pos++
            val fracStart = s.pos
            while (s.pos < s.src.length && s.src[s.pos] in '0'..'9') s.pos++
            if (s.pos == fracStart) return null // Reject "1."
        }
        if (s.pos < s.src.length && (s.src[s.pos] == 'e' || s.src[s.pos] == 'E')) {
            isFloat = true
            s.pos++
            if (s.pos < s.src.length && (s.src[s.pos] == '+' || s.src[s.pos] == '-')) s.pos++
            val expStart = s.pos
            while (s.pos < s.src.length && s.src[s.pos] in '0'..'9') s.pos++
            if (s.pos == expStart) return null // Reject "1e"
        }
        val numStr = s.src.substring(start, s.pos)
        return if (isFloat) numStr.toDoubleOrNull() else numStr.toLongOrNull() ?: numStr.toDoubleOrNull()
    }
}
