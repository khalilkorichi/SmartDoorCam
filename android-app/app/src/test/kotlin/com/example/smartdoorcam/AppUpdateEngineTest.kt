package com.example.smartdoorcam

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AppUpdateEngineTest {

    @Test
    fun semVerParsesPrefixesPreReleasesAndComparesAccurately() {
        assertTrue(AppUpdateEngine.isNewerVersion("v3.35.0", "3.30.0"))
        assertTrue(AppUpdateEngine.isNewerVersion("3.31.0", "v3.30.9"))
        assertTrue(AppUpdateEngine.isNewerVersion("v4.0.0", "3.99.99"))
        assertFalse(AppUpdateEngine.isNewerVersion("v3.31.0", "3.31.0"))
        assertFalse(AppUpdateEngine.isNewerVersion("v3.29.5", "3.31.0"))

        // Pre-release SemVer 2.0 rules: stable > rc > beta.10 > beta.2 > alpha
        assertTrue(AppUpdateEngine.isNewerVersion("v3.32.0", "3.32.0-rc.1"))
        assertFalse(AppUpdateEngine.isNewerVersion("v3.32.0-rc.1", "3.32.0"))
        assertTrue(AppUpdateEngine.isNewerVersion("3.32.0-beta.10", "3.32.0-beta.2"))
        assertTrue(AppUpdateEngine.isNewerVersion("3.32.0-rc.1", "3.32.0-beta.9"))

        // Invalid tags fail closed
        assertNull(SemVer.parseOrNull("invalid_tag"))
        assertFalse(AppUpdateEngine.isNewerVersion("invalid_tag", "3.31.0"))
    }

    @Test
    fun githubUrlValidatorAllowsOnlyOfficialHttpsHostsAndRejectsBypassTricks() {
        assertTrue(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://api.github.com/repos/khalilkorichi/SmartDoorCam/releases/latest"))
        assertTrue(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/app-arm64-v8a-release.apk"))
        assertTrue(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset-2e65be/abc"))
        assertTrue(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://release-assets.githubusercontent.com/github-production-release-asset/xyz"))

        // Reject cleartext HTTP, lookalike domains, userInfo@host, and non-GitHub hosts
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl("http://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/a.apk"))
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://github.com.evil.example/a.apk"))
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://evil.example@github.com/a.apk"))
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://evil.example/a.apk"))
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl("file:///sdcard/update.apk"))
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl(""))
    }

    @Test
    fun selectBestApkAssetMatchesDeviceAbiPriorityAndUniversalFallback() {
        val arm64 = ReleaseAsset("SmartDoorCam-v3.32.0-arm64-v8a.apk", "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/arm64.apk", 42_000_000)
        val armv7 = ReleaseAsset("SmartDoorCam-v3.32.0-armeabi-v7a.apk", "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/armv7.apk", 38_000_000)
        val x8664 = ReleaseAsset("SmartDoorCam-v3.32.0-x86_64.apk", "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/x86_64.apk", 44_000_000)
        val universal = ReleaseAsset("SmartDoorCam-v3.32.0-universal.apk", "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/universal.apk", 75_000_000)
        val evilApk = ReleaseAsset("SmartDoorCam-v3.32.0-arm64-v8a.apk", "https://evil.example/malware.apk", 10_000)

        val all = listOf(armv7, x8664, arm64, universal)
        assertEquals(arm64, AppUpdateEngine.selectBestApkAsset(all, listOf("arm64-v8a", "armeabi-v7a")))
        assertEquals(armv7, AppUpdateEngine.selectBestApkAsset(all, listOf("armeabi-v7a")))
        assertEquals(x8664, AppUpdateEngine.selectBestApkAsset(all, listOf("x86_64", "x86")))
        assertEquals(universal, AppUpdateEngine.selectBestApkAsset(listOf(x8664, universal), listOf("arm64-v8a")))

        // Must never pick an untrusted host or incompatible ABI when no universal fallback exists
        assertNull(AppUpdateEngine.selectBestApkAsset(listOf(evilApk), listOf("arm64-v8a")))
        assertNull(AppUpdateEngine.selectBestApkAsset(listOf(x8664), listOf("arm64-v8a")))
    }

    @Test
    fun parseGitHubReleaseJsonExtractsArabicChangelogChecksumAssetAndSha256Digest() {
        val sampleSha = "a1b2c3d4e5f60708090a0b0c0d0e0f1011121314151617181920212223242526"
        val json = """
            {
              "tag_name": "v3.35.0",
              "name": "تحديث كاميرا الباب الذكية v3.35.0",
              "draft": false,
              "prerelease": false,
              "published_at": "2026-12-08T03:00:00Z",
              "html_url": "https://github.com/khalilkorichi/SmartDoorCam/releases/tag/v3.35.0",
              "body": "## المزايا الجديدة\n- **نظام حركة فيزيائي** MaterialExpressiveTheme\n- تحسين سرعة الإقلاع وتقليل استهلاك الذاكرة\n- حماية كاملة لجسر WebView\n\n$sampleSha  app-arm64-v8a-debug.apk",
              "assets": [
                {
                  "name": "app-arm64-v8a-debug.apk",
                  "browser_download_url": "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.35.0/app-arm64-v8a-debug.apk",
                  "size": 83637030,
                  "content_type": "application/vnd.android.package-archive",
                  "digest": "sha256:$sampleSha"
                },
                {
                  "name": "checksums.txt",
                  "browser_download_url": "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.35.0/checksums.txt",
                  "size": 256,
                  "content_type": "text/plain"
                }
              ]
            }
        """.trimIndent()

        val info = AppUpdateEngine.parseGitHubReleaseJson(json, listOf("arm64-v8a", "armeabi-v7a"))
        assertNotNull(info)
        assertEquals("v3.35.0", info!!.tagName)
        assertEquals("3.35.0", info.versionName)
        assertEquals("2026-12-08", AppUpdateEngine.formatPublishedDate(info.publishedAtIso))
        assertEquals("app-arm64-v8a-debug.apk", info.selectedAsset?.name)
        assertEquals(83637030L, info.selectedAsset?.sizeBytes)
        assertEquals(sampleSha, info.expectedSha256)
        assertNotNull(info.checksumAssetUrl)
        assertEquals(3, info.changelogItems.size)
        assertTrue(info.changelogItems[0].contains("نظام حركة فيزيائي"))
        assertFalse("Raw SHA-256 lines must be excluded from user changelog bullets", info.changelogItems.any { it.contains(sampleSha) })

        // Drafts and prereleases rejected by default
        val draftJson = json.replace("\"draft\": false", "\"draft\": true")
        assertNull(AppUpdateEngine.parseGitHubReleaseJson(draftJson, listOf("arm64-v8a")))
        val preJson = json.replace("\"prerelease\": false", "\"prerelease\": true")
        assertNull(AppUpdateEngine.parseGitHubReleaseJson(preJson, listOf("arm64-v8a")))
    }

    @Test
    fun checksumExtractionSpeedEmaAndSha256VerificationWorkDeterministically() {
        val shaArm64 = "1111111111111111111111111111111111111111111111111111111111111111"
        val shaX64 = "2222222222222222222222222222222222222222222222222222222222222222"
        val checksumsTxt = """
            $shaArm64  app-arm64-v8a-debug.apk
            $shaX64 *app-x86_64-debug.apk
        """.trimIndent()

        assertEquals(shaArm64, AppUpdateEngine.extractSha256ForAsset(checksumsTxt, "app-arm64-v8a-debug.apk"))
        assertEquals(shaX64, AppUpdateEngine.extractSha256ForAsset(checksumsTxt, "app-x86_64-debug.apk"))
        assertNull(AppUpdateEngine.extractSha256ForAsset(checksumsTxt, "missing.apk"))

        assertTrue(AppUpdateEngine.verifySha256Hex(shaArm64.uppercase(), shaArm64))
        assertFalse(AppUpdateEngine.verifySha256Hex(shaArm64, shaX64))
        assertTrue("Null expected SHA-256 passes when release publishes no checksum", AppUpdateEngine.verifySha256Hex(shaArm64, null))

        val ema1 = AppUpdateEngine.computeEmaSpeed(0.0, 2_000_000.0)
        assertEquals(2_000_000.0, ema1, 0.01)
        val ema2 = AppUpdateEngine.computeEmaSpeed(ema1, 4_000_000.0, alpha = 0.25)
        assertEquals(2_500_000.0, ema2, 0.01)

        assertEquals("14.2 MB", AppUpdateEngine.formatBytes((14.2 * 1024 * 1024).toLong()))
        assertTrue(AppUpdateEngine.formatSpeedArabic(2.5 * 1024 * 1024).contains("MB/ث"))
        assertTrue(AppUpdateEngine.formatEtaArabic(20 * 1024 * 1024L, 2.0 * 1024 * 1024).contains("10"))
    }

    private fun sha256Of(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun resumableTransferCompletesRedirectDownloadAndVerifiesSha256() = runBlocking {
        val payload = ByteArray(192 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val expectedSha = sha256Of(payload)
        val tmpDir = Files.createTempDirectory("sdc_upd_full").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val port = server.address.port
            server.createContext("/releases/app.apk") { ex ->
                ex.responseHeaders.add("Location", "http://127.0.0.1:$port/cdn/app.apk")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            server.createContext("/cdn/app.apk") { ex ->
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.start()

            val partFile = File(tmpDir, "update_pending.apk.part")
            val finalFile = File(tmpDir, "SmartDoorCam_v3.35.0.apk")
            val progressCount = AtomicInteger(0)
            val outcome = ResumableUpdateTransfer.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/releases/app.apk",
                partFile = partFile,
                finalFile = finalFile,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                pauseRequested = AtomicBoolean(false),
                onProgress = { progressCount.incrementAndGet() }
            )
            assertTrue("Expected Completed outcome, got $outcome", outcome is TransferOutcome.Completed)
            val done = outcome as TransferOutcome.Completed
            assertEquals(expectedSha, done.actualSha256)
            assertTrue(done.verifiedWithExpected)
            assertTrue(finalFile.exists())
            assertFalse("Temporary .part file must be removed after rename", partFile.exists())
            assertEquals(payload.size.toLong(), finalFile.length())
            assertTrue("Progress callbacks should fire", progressCount.get() >= 2)
        } finally {
            server.stop(0)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun resumableTransferSupportsPauseAndHttp206ResumeWithByteExactSha256() = runBlocking {
        val payload = ByteArray(512 * 1024) { idx -> ((idx * 17 + 13) and 0xFF).toByte() }
        val expectedSha = sha256Of(payload)
        val tmpDir = Files.createTempDirectory("sdc_upd_resume").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val observedRangeHeader = AtomicReference<String?>(null)
        try {
            val port = server.address.port
            server.createContext("/app.apk") { ex ->
                val range = ex.requestHeaders.getFirst("Range")
                if (range != null && range.startsWith("bytes=")) {
                    observedRangeHeader.set(range)
                    val start = range.removePrefix("bytes=").substringBefore('-').toIntOrNull() ?: 0
                    val rem = payload.size - start
                    ex.responseHeaders.add("Content-Range", "bytes $start-${payload.size - 1}/${payload.size}")
                    ex.sendResponseHeaders(206, rem.toLong())
                    ex.responseBody.use { out ->
                        var off = start
                        while (off < payload.size) {
                            val step = minOf(8192, payload.size - off)
                            out.write(payload, off, step)
                            off += step
                        }
                    }
                } else {
                    ex.sendResponseHeaders(200, payload.size.toLong())
                    ex.responseBody.use { out ->
                        var off = 0
                        while (off < payload.size) {
                            val step = minOf(8192, payload.size - off)
                            out.write(payload, off, step)
                            out.flush()
                            off += step
                            Thread.sleep(2L)
                        }
                    }
                }
            }
            server.start()

            val partFile = File(tmpDir, "update_pending.apk.part")
            val finalFile = File(tmpDir, "SmartDoorCam_v3.35.0.apk")
            val pauseFlag = AtomicBoolean(false)

            // Phase 1: Pause mid-stream once at least 64 KB arrived
            val pausedOutcome = ResumableUpdateTransfer.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/app.apk",
                partFile = partFile,
                finalFile = finalFile,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                pauseRequested = pauseFlag,
                onProgress = { snap ->
                    if (snap.downloadedBytes >= 64 * 1024L) pauseFlag.set(true)
                }
            )
            assertTrue("Expected Paused outcome, got $pausedOutcome", pausedOutcome is TransferOutcome.Paused)
            assertTrue("Part file must exist on disk while paused", partFile.exists())
            val pausedBytes = partFile.length()
            assertTrue("Paused bytes must be partial (0 < $pausedBytes < ${payload.size})", pausedBytes in 1L until payload.size.toLong())

            // Phase 2: Resume with HTTP Range -> 206 Partial Content
            pauseFlag.set(false)
            val resumedOutcome = ResumableUpdateTransfer.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/app.apk",
                partFile = partFile,
                finalFile = finalFile,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                pauseRequested = pauseFlag,
                onProgress = {}
            )
            assertEquals("bytes=$pausedBytes-", observedRangeHeader.get())
            assertTrue("Expected Completed outcome after resume, got $resumedOutcome", resumedOutcome is TransferOutcome.Completed)
            assertEquals(expectedSha, (resumedOutcome as TransferOutcome.Completed).actualSha256)
            assertEquals(payload.size.toLong(), finalFile.length())
        } finally {
            server.stop(0)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun resumableTransferHandles200FallbackRejectsShaMismatchAndBlocksUntrustedRedirect() = runBlocking {
        val payload = ByteArray(96 * 1024) { idx -> ((idx * 13 + 5) and 0xFF).toByte() }
        val expectedSha = sha256Of(payload)
        val wrongSha = "0".repeat(64)
        val tmpDir = Files.createTempDirectory("sdc_upd_sec").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val port = server.address.port
            // Server intentionally ignores Range header and always replies 200 OK
            server.createContext("/full_only.apk") { ex ->
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            // Server attempts open redirect to an untrusted host
            server.createContext("/evil_redirect.apk") { ex ->
                ex.responseHeaders.add("Location", "https://evil.attacker.example/malware.apk")
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            server.start()

            // 1. Pre-populate stale .part bytes -> 200 OK fallback must truncate & match SHA-256 cleanly
            val partFile1 = File(tmpDir, "fallback.part").apply { writeBytes(ByteArray(32 * 1024) { 0x42 }) }
            val finalFile1 = File(tmpDir, "fallback.apk")
            val ok200 = ResumableUpdateTransfer.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/full_only.apk",
                partFile = partFile1,
                finalFile = finalFile1,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = expectedSha,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                pauseRequested = AtomicBoolean(false),
                onProgress = {}
            )
            assertTrue("200 OK fallback must succeed without file corruption: $ok200", ok200 is TransferOutcome.Completed)
            assertEquals(expectedSha, (ok200 as TransferOutcome.Completed).actualSha256)

            // 2. SHA-256 mismatch must fail and delete the corrupted .part file
            val partFile2 = File(tmpDir, "badsha.part")
            val finalFile2 = File(tmpDir, "badsha.apk")
            val badSha = ResumableUpdateTransfer.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/full_only.apk",
                partFile = partFile2,
                finalFile = finalFile2,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = wrongSha,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                pauseRequested = AtomicBoolean(false),
                onProgress = {}
            )
            assertTrue("SHA-256 mismatch must fail", badSha is TransferOutcome.Failed)
            assertFalse("Corrupted .part must be deleted", partFile2.exists())
            assertFalse("Final APK must never be written on SHA-256 mismatch", finalFile2.exists())

            // 3. Untrusted redirect hop must be blocked immediately
            val partFile3 = File(tmpDir, "evil.part")
            val finalFile3 = File(tmpDir, "evil.apk")
            val blocked = ResumableUpdateTransfer.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/evil_redirect.apk",
                partFile = partFile3,
                finalFile = finalFile3,
                expectedSizeBytes = 0L,
                expectedSha256 = null,
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                pauseRequested = AtomicBoolean(false),
                onProgress = {}
            )
            assertTrue("Redirect to untrusted host must be blocked", blocked is TransferOutcome.Failed)
            assertFalse(finalFile3.exists())
        } finally {
            server.stop(0)
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun cycle6HardeningRejectsMalformedJsonMatchesExactShaBoundariesAndIsolatesPartFiles() {
        // 1. Malformed JSON payloads must return null (not partially parsed maps/lists)
        assertNull(AppUpdateEngine.parseGitHubReleaseJson("""{"tag_name": "v3.32.0",}""", listOf("arm64-v8a")))
        assertNull(AppUpdateEngine.parseGitHubReleaseJson("""{"tag_name": "v3.32.0", "assets": [1, 2, ]}""", listOf("arm64-v8a")))
        assertNull(AppUpdateEngine.parseGitHubReleaseJson("""{"tag_name": "v3.32.0", "id": -}""", listOf("arm64-v8a")))
        assertNull(AppUpdateEngine.parseGitHubReleaseJson("""{"tag_name": "v3.32.0", "id": 1e}""", listOf("arm64-v8a")))

        // 2. SHA-256 checksum boundary matching must NOT confuse suffix-matching filenames
        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val multiChecksums = """
            $shaA  my-app.apk
            $shaB  app.apk
        """.trimIndent()
        assertEquals(shaB, AppUpdateEngine.extractSha256ForAsset(multiChecksums, "app.apk"))
        assertEquals(shaA, AppUpdateEngine.extractSha256ForAsset(multiChecksums, "my-app.apk"))
        assertNull(AppUpdateEngine.extractSha256ForAsset("$shaA  my-app.apk", "app.apk"))
        assertEquals(shaA, AppUpdateEngine.extractSha256ForAsset("$shaA  *dist/app.apk", "app.apk"))

        // 3. SemVer 64-bit numeric pre-release ordering & empty dot-segment rejection
        assertNull(SemVer.parseOrNull("1.0.0-a..b"))
        assertTrue(AppUpdateEngine.isNewerVersion("1.0.0-9999999999", "1.0.0-10"))

        // 4. Host allowlist rejects non-443 ports and codeload.github.com
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://github.com:8443/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/app.apk"))
        assertFalse(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://codeload.github.com/khalilkorichi/SmartDoorCam/zip/main"))
        assertTrue(AppUpdateEngine.isAllowedGitHubDownloadUrl("https://github.com:443/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/app.apk"))

        // 5. ABI selection must NOT match x86-64 APK on an x86-only device
        val assets = listOf(
            ReleaseAsset("SmartDoorCam-x86-64.apk", "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/SmartDoorCam-x86-64.apk", 10_000_000L),
            ReleaseAsset("SmartDoorCam-universal.apk", "https://github.com/khalilkorichi/SmartDoorCam/releases/download/v3.32.0/SmartDoorCam-universal.apk", 18_000_000L)
        )
        assertEquals("SmartDoorCam-universal.apk", AppUpdateEngine.selectBestApkAsset(assets, listOf("x86"))?.name)

        // 6. Scoped part/APK base filenames isolate different versions & assets cleanly
        val baseV32 = AppUpdateDownloader.scopedBaseName("v3.32.0", "app-arm64-v8a-release.apk")
        val baseV35 = AppUpdateDownloader.scopedBaseName("v3.35.0", "app-arm64-v8a-release.apk")
        val baseAlt = AppUpdateDownloader.scopedBaseName("v3.32.0", "app-x86_64-release.apk")
        assertNotEquals(baseV32, baseV35)
        assertNotEquals(baseV32, baseAlt)
        assertEquals(baseV32, AppUpdateDownloader.scopedBaseName("v3.32.0", "app-arm64-v8a-release.apk"))

        // 7. Content-Range start parser validation
        assertEquals(1024L, ResumableUpdateTransfer.parseContentRangeStart("bytes 1024-2047/2048"))
        assertEquals(0L, ResumableUpdateTransfer.parseContentRangeStart("BYTES 0-99/*"))
        assertNull(ResumableUpdateTransfer.parseContentRangeStart("bytes */2048"))
        assertNull(ResumableUpdateTransfer.parseContentRangeStart("invalid"))
    }

    @Test
    fun resumableTransferRejectsMismatched206ContentRangeStart() = runBlocking {
        val payload = ByteArray(40 * 1024) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
        val tmpDir = Files.createTempDirectory("sdc_upd_range_bad").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val port = server.address.port
            // Misbehaving proxy replies 206 Partial Content starting at byte 0 instead of requested offset!
            server.createContext("/bad_206.apk") { ex ->
                ex.responseHeaders.add("Content-Range", "bytes 0-${payload.size - 1}/${payload.size}")
                ex.sendResponseHeaders(206, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.start()

            val partFile = File(tmpDir, "mismatch.part").apply { writeBytes(ByteArray(16 * 1024) { 0x11 }) }
            val finalFile = File(tmpDir, "mismatch.apk")
            val out = ResumableUpdateTransfer.downloadResumable(
                downloadUrl = "http://127.0.0.1:$port/bad_206.apk",
                partFile = partFile,
                finalFile = finalFile,
                expectedSizeBytes = payload.size.toLong(),
                expectedSha256 = sha256Of(payload),
                urlValidator = { it.startsWith("http://127.0.0.1:$port/") },
                pauseRequested = AtomicBoolean(false),
                onProgress = {}
            )
            assertTrue("Mismatched 206 Content-Range start must fail safely", out is TransferOutcome.Failed)
            assertFalse("Corrupted .part must be removed on mismatched 206 Content-Range", partFile.exists())
            assertFalse(finalFile.exists())
        } finally {
            server.stop(0)
            tmpDir.deleteRecursively()
        }
    }
}
