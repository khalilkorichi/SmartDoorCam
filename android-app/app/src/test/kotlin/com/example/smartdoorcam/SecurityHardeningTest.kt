package com.example.smartdoorcam

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SecurityHardeningTest {

    @Test
    fun buildConfigContainsZeroHardcodedSecrets() {
        val forbidden = listOf("SECRET", "ACCESS_ID", "TOKEN", "UID", "DEVICE_ID", "SCENE_ID")
        val fields = BuildConfig::class.java.declaredFields.map { it.name.uppercase() }
        for (name in fields) {
            for (bad in forbidden) {
                assertFalse("BuildConfig must NOT expose secret field: $name", name.contains(bad))
            }
        }
    }

    @Test
    fun pbkdf2V2_600k_pinBundleRoundTripAndRejectsWrongPinOrShortPin() {
        assertEquals(600_000, SecurityCrypto.PBKDF2_ITERATIONS_V2)

        // Short PIN (<6) must be rejected
        var threw = false
        try {
            SecurityCrypto.encryptPinBundle("secret".toByteArray(), "1234", "SDC2:")
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Short PIN must be rejected", threw)

        val payload = """{"access_id":"id_test","access_secret":"sec_test","device_id":"dev_1"}""".toByteArray(Charsets.UTF_8)
        val encoded = SecurityCrypto.encryptPinBundle(payload, "Str0ngPin!99", "SDC2:")
        assertTrue(encoded.startsWith("SDC2:"))

        // Valid PIN decrypts cleanly
        val dec = SecurityCrypto.decryptPinBundle(encoded, "Str0ngPin!99", "SDC2:", "SDC1:")
        assertNotNull(dec)
        assertArrayEquals(payload, dec)

        // Wrong PIN fails
        assertNull(SecurityCrypto.decryptPinBundle(encoded, "WrongPin!99", "SDC2:", "SDC1:"))

        // Tampered ciphertext fails GCM tag verification
        val raw = Base64.getDecoder().decode(encoded.removePrefix("SDC2:"))
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = "SDC2:" + Base64.getEncoder().encodeToString(raw)
        assertNull(SecurityCrypto.decryptPinBundle(tampered, "Str0ngPin!99", "SDC2:", "SDC1:"))
    }

    @Test
    fun legacySdc1BundleRemainsBackwardCompatible() {
        // Construct a genuine legacy SDC1 bundle using 65,536 iterations & no AAD
        val pin = "1234"
        val plain = """{"device_id":"legacy_dev"}""".toByteArray(Charsets.UTF_8)
        val salt = SecurityCrypto.randomBytes(16)
        val iv = SecurityCrypto.randomBytes(12)
        val key = SecurityCrypto.derivePinKey(pin, salt, SecurityCrypto.PBKDF2_ITERATIONS_LEGACY)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(plain)
        val combined = salt + iv + ct
        val legacyStr = "SDC1:" + Base64.getEncoder().encodeToString(combined)

        val dec = SecurityCrypto.decryptPinBundle(legacyStr, pin, "SDC2:", "SDC1:")
        assertNotNull(dec)
        assertArrayEquals(plain, dec)
    }

    @Test
    fun localEnvelopeAes256GcmIsFastAuthenticatedAndMigrationSafe() {
        val dek = SecretKeySpec(SecurityCrypto.randomBytes(32), "AES")
        val fakeBiometricJson = """[{"id":"f1","name":"Ali","embedding":[0.123,0.456,-0.789]}]""".repeat(10).toByteArray(Charsets.UTF_8)

        val t0 = System.nanoTime()
        val sealed = SecurityCrypto.encryptEnvelopeBytes(dek, fakeBiometricJson)
        val unsealed = SecurityCrypto.decryptEnvelopeBytes(dek, sealed)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

        assertTrue(SecurityCrypto.isEncryptedEnvelope(sealed))
        assertNotNull(unsealed)
        assertArrayEquals(fakeBiometricJson, unsealed)
        // Performance check: hardware/JVM AES-GCM must stay ultra-fast
        assertTrue("AES-256-GCM envelope took too long: ${elapsedMs}ms", elapsedMs < 200.0)

        // Tampered sealed envelope must return null
        val bad = sealed.copyOf()
        bad[bad.lastIndex] = (bad[bad.lastIndex].toInt() xor 0x01).toByte()
        assertNull(SecurityCrypto.decryptEnvelopeBytes(dek, bad))

        // Legacy unencrypted file bytes pass through seamlessly for migration
        val legacyPlain = """[{"id":"old"}]""".toByteArray(Charsets.UTF_8)
        assertFalse(SecurityCrypto.isEncryptedEnvelope(legacyPlain))
        assertArrayEquals(legacyPlain, SecurityCrypto.decryptEnvelopeBytes(dek, legacyPlain))
    }

    @Test
    fun lanFaceSyncAesGcmAndAntiReplay() {
        val token = "a".repeat(64)
        val now = 1_733_512_345_678L
        val plain = """{"faces":[{"id":"u1","embedding":[0.1,0.2]}]}""".toByteArray(Charsets.UTF_8)

        val env = SecurityCrypto.encryptLanSyncPayload(token, plain, now)
        val dec = SecurityCrypto.decryptLanSyncPayload(token, env.ts, env.ivB64, env.ctB64, now + 10_000L)
        assertNotNull(dec)
        assertArrayEquals(plain, dec)

        // Wrong token rejected
        assertNull(SecurityCrypto.decryptLanSyncPayload("b".repeat(64), env.ts, env.ivB64, env.ctB64, now))

        // Replay outside 5-minute window rejected
        assertNull(SecurityCrypto.decryptLanSyncPayload(token, env.ts, env.ivB64, env.ctB64, now + 350_000L))

        // Tampered timestamp (mismatching AAD) rejected
        assertNull(SecurityCrypto.decryptLanSyncPayload(token, env.ts + 1L, env.ivB64, env.ctB64, now))
    }

    @Test
    fun doorSecurityGateBlocksLockedCellularAndSafeMode() {
        assertEquals(
            DoorSecurityGate.REASON_LOCKED,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = true,
                safeHoldToOpen = false,
                confirmOnCellular = false,
                isCellularNetwork = false
            )
        )
        assertEquals(
            DoorSecurityGate.REASON_SAFE_MODE,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = true,
                confirmOnCellular = false,
                isCellularNetwork = false
            )
        )
        assertEquals(
            DoorSecurityGate.REASON_CELLULAR,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = false,
                confirmOnCellular = true,
                isCellularNetwork = true
            )
        )
        assertNull(
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = false,
                confirmOnCellular = true,
                isCellularNetwork = false
            )
        )
    }

    @Test
    fun urlPolicyBlocksCleartextInternetAllowsHttpsAndPrivateLan() {
        assertTrue(SecurityCrypto.isAllowedServerUrl("https://openapi.tuyaeu.com"))
        assertTrue(SecurityCrypto.isAllowedServerUrl("https://home.example.com:8443"))
        assertTrue(SecurityCrypto.isAllowedServerUrl("http://127.0.0.1:8787"))
        assertTrue(SecurityCrypto.isAllowedServerUrl("http://localhost:8787"))
        assertTrue(SecurityCrypto.isAllowedServerUrl("http://192.168.100.2:8787"))
        assertTrue(SecurityCrypto.isAllowedServerUrl("http://10.0.2.2:8787"))

        assertFalse(SecurityCrypto.isAllowedServerUrl("http://openapi.tuyaeu.com"))
        assertFalse(SecurityCrypto.isAllowedServerUrl("http://evil.example.com:8787"))
        assertFalse(SecurityCrypto.isAllowedServerUrl("http://8.8.8.8:8787"))
        assertFalse(SecurityCrypto.isAllowedServerUrl("javascript:alert(1)"))
    }

    @Test
    fun bitmapDownsamplingComputesSafePowerOfTwoInSampleSize() {
        assertEquals(1, ImageSizingMath.computeInSampleSize(1280, 720, 1440))
        assertEquals(2, ImageSizingMath.computeInSampleSize(3840, 2160, 1440))
        assertEquals(4, ImageSizingMath.computeInSampleSize(6000, 4000, 1440))
        assertEquals(2, ImageSizingMath.computeInSampleSize(1280, 720, 360))
        assertEquals(1, ImageSizingMath.computeInSampleSize(0, 0, 360))
    }

    @Test
    fun seekableEncryptedVideoSdcv1SupportsRangeSeekRandomReadAndTamperDetection() {
        val dek = SecretKeySpec(SecurityCrypto.randomBytes(32), "AES")
        // 200 KB synthetic video crossing 4 chunks (chunkSize = 65536)
        val plainVideo = SecurityCrypto.randomBytes(200_123)
        val tmpPlain = File.createTempFile("sdc_plain_", ".mp4")
        val tmpEnc = File.createTempFile("sdc_enc_", ".mp4")
        try {
            tmpPlain.writeBytes(plainVideo)
            val savedLen = SecurityCrypto.encryptSeekableVideoFile(dek, tmpPlain, tmpEnc)
            assertEquals(plainVideo.size.toLong(), savedLen)
            assertTrue(SecurityCrypto.isSeekableEncryptedVideo(tmpEnc))
            assertEquals(plainVideo.size.toLong(), SecurityCrypto.readSeekableVideoPlainLength(tmpEnc))

            // 1) Full stream decryption matches byte-for-byte
            val fullOut = ByteArrayOutputStream()
            SecurityCrypto.decryptSeekableVideoToStream(dek, tmpEnc, fullOut)
            assertArrayEquals(plainVideo, fullOut.toByteArray())

            // 2) Cross-chunk HTTP 206 Range seek (chunk 1 middle -> chunk 3 middle) matches byte-for-byte
            val rangeStart = 60_000L
            val rangeEnd = 150_000L
            val rangeOut = ByteArrayOutputStream()
            SecurityCrypto.streamDecryptSeekableVideoRange(dek, tmpEnc, rangeStart, rangeEnd, rangeOut)
            assertArrayEquals(
                plainVideo.copyOfRange(rangeStart.toInt(), rangeEnd.toInt() + 1),
                rangeOut.toByteArray()
            )

            // 3) Random-access MediaDataSource readAt near EOF matches byte-for-byte
            RandomAccessFile(tmpEnc, "r").use { raf ->
                val hdr = SecurityCrypto.readSeekableVideoHeader(raf)!!
                val tailBuf = ByteArray(4096)
                val n = SecurityCrypto.readSeekableVideoAt(dek, hdr, raf, 198_000L, tailBuf, 0, tailBuf.size)
                assertEquals(plainVideo.size - 198_000, n)
                assertArrayEquals(
                    plainVideo.copyOfRange(198_000, plainVideo.size),
                    tailBuf.copyOfRange(0, n)
                )
            }

            // 4) Tampering a byte inside chunk 2 fails GCM tag verification!
            val rawEnc = tmpEnc.readBytes()
            rawEnc[100_000] = (rawEnc[100_000].toInt() xor 0xFF).toByte()
            tmpEnc.writeBytes(rawEnc)
            var failed = false
            try {
                SecurityCrypto.streamDecryptSeekableVideoRange(dek, tmpEnc, 65_536L, 131_071L, ByteArrayOutputStream())
            } catch (_: Exception) {
                failed = true
            }
            assertTrue("Tampered SDCV1 chunk must fail GCM authentication", failed)
        } finally {
            tmpPlain.delete()
            tmpEnc.delete()
        }
    }

    @Test
    fun lanTlsNormalizeUpgradesPrivateLanHttpToHttpsPreservesLoopback() {
        assertEquals("https://192.168.100.2:8787", LanTlsTrust.normalizeLanServerUrl("http://192.168.100.2:8787/"))
        assertEquals("https://10.0.2.2:8787", LanTlsTrust.normalizeLanServerUrl("http://10.0.2.2:8787"))
        assertEquals("http://127.0.0.1:8787", LanTlsTrust.normalizeLanServerUrl("http://127.0.0.1:8787"))
        assertEquals("https://openapi.tuyaeu.com", LanTlsTrust.normalizeLanServerUrl("https://openapi.tuyaeu.com"))
    }

    @Test
    fun webViewSslErrorSelectsErrorUrlBeforeDataViewUrl() {
        val chosen1 = LanTlsTrust.selectSslErrorUrl(
            errorUrl = "https://192.168.1.44:8787/media/recordings/rec_1.mp4",
            viewUrl = "data:text/html;charset=utf-8;base64,PGh0bWw+"
        )
        assertEquals("192.168.1.44", LanTlsTrust.extractHost(chosen1))

        val chosen2 = LanTlsTrust.selectSslErrorUrl(
            errorUrl = "https://evil.example.com/steal",
            viewUrl = "https://192.168.1.44:8787/"
        )
        assertEquals("evil.example.com", LanTlsTrust.extractHost(chosen2))
        assertFalse(SecurityCrypto.isLoopbackOrPrivateLanHost(LanTlsTrust.extractHost(chosen2)))
    }

    @Test
    fun localBridgeHostHeaderValidationBlocksDnsRebinding() {
        assertTrue(LocalTuyaBridgeServer.isAllowedLocalHost("127.0.0.1:41234", 41234))
        assertTrue(LocalTuyaBridgeServer.isAllowedLocalHost("localhost:41234", 41234))
        assertTrue(LocalTuyaBridgeServer.isAllowedLocalHost("[::1]:41234", 41234))
        assertFalse(LocalTuyaBridgeServer.isAllowedLocalHost("evil.com:41234", 41234))
        assertFalse(LocalTuyaBridgeServer.isAllowedLocalHost("127.0.0.1:9999", 41234))
        assertFalse(LocalTuyaBridgeServer.isAllowedLocalHost("192.168.1.5:41234", 41234))
    }

    @Test
    fun timeFormattersValidateHhMmAndFormat12HourSchedulesAndDays() {
        assertTrue(TimeFormatters.isValidHhMm("00:00"))
        assertTrue(TimeFormatters.isValidHhMm("23:59"))
        assertFalse(TimeFormatters.isValidHhMm("24:00"))
        assertFalse(TimeFormatters.isValidHhMm("12:60"))
        assertFalse(TimeFormatters.isValidHhMm("abc"))

        assertEquals("10:00 م", TimeFormatters.format12HourHm("22:00"))
        assertEquals("6:00 ص", TimeFormatters.format12HourHm("06:00"))
        assertEquals("12:00 ص", TimeFormatters.format12HourHm("00:00"))
        assertEquals("12:30 م", TimeFormatters.format12HourHm("12:30"))

        assertEquals("كل الأيام", TimeFormatters.formatDaysArabic(listOf(0, 1, 2, 3, 4, 5, 6)))
        assertEquals("الإثنين، الجمعة", TimeFormatters.formatDaysArabic(listOf(4, 0)))
    }

    @Test
    fun doorSecurityGateEnforcesAppLockAndDeviceLockPolicies() {
        assertEquals(
            DoorSecurityGate.REASON_LOCKED,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = true,
                safeHoldToOpen = false,
                confirmOnCellular = false,
                isCellularNetwork = false,
                appLockRequiresDoorAuth = true
            )
        )
        assertEquals(
            DoorSecurityGate.REASON_APP_LOCK,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = false,
                confirmOnCellular = false,
                isCellularNetwork = false,
                appLockRequiresDoorAuth = true
            )
        )
        assertEquals(
            DoorSecurityGate.REASON_SAFE_MODE,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = true,
                confirmOnCellular = false,
                isCellularNetwork = false,
                appLockRequiresDoorAuth = false
            )
        )
        assertEquals(
            DoorSecurityGate.REASON_CELLULAR,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = false,
                confirmOnCellular = true,
                isCellularNetwork = true,
                appLockRequiresDoorAuth = false
            )
        )
        assertNull(
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = false,
                confirmOnCellular = true,
                isCellularNetwork = false,
                appLockRequiresDoorAuth = false
            )
        )
    }

    @Test
    fun eventsEngineSeparatesKnownAndUnknownFaces() {
        val unknownEv = DoorEventItem("1", "2026-12-07 10:00:00", "face_unknown", "warning", "زائر مجهول", "تفاصيل", null, null)
        val knownEv = DoorEventItem("2", "2026-12-07 10:05:00", "face_known", "info", "خليل", "وصل للمنزل", null, null)
        assertTrue(EventsEngine.matchesCategory(unknownEv, "face_unknown"))
        assertFalse(EventsEngine.matchesCategory(unknownEv, "face_known"))
        assertTrue(EventsEngine.matchesCategory(unknownEv, "face"))
        assertTrue(EventsEngine.matchesCategory(knownEv, "face_known"))
        assertFalse(EventsEngine.matchesCategory(knownEv, "face_unknown"))
        assertTrue(EventsEngine.matchesCategory(knownEv, "face"))
    }

    @Test
    fun batteryOptimizationPromptPolicyRespectsLockWhitelistAndCooldown() {
        val freshRestricted = BackgroundHealthStatus(
            isBatteryUnrestricted = false,
            hasNotificationPermission = true,
            promptDismissedInSession = false,
            lastDismissedAtMs = 0L
        )
        assertTrue(BatteryOptimizationHelper.shouldPromptOnLaunch(freshRestricted, appLocked = false, nowMs = 1_000_000L))
        assertFalse(BatteryOptimizationHelper.shouldPromptOnLaunch(freshRestricted, appLocked = true, nowMs = 1_000_000L))

        val alreadyUnrestricted = freshRestricted.copy(isBatteryUnrestricted = true)
        assertFalse(BatteryOptimizationHelper.shouldPromptOnLaunch(alreadyUnrestricted, appLocked = false, nowMs = 1_000_000L))

        val dismissedInSession = freshRestricted.copy(promptDismissedInSession = true, lastDismissedAtMs = 1_000_000L)
        assertFalse(BatteryOptimizationHelper.shouldPromptOnLaunch(dismissedInSession, appLocked = false, nowMs = 2_000_000L))

        val dismissedWithinCooldown = freshRestricted.copy(promptDismissedInSession = false, lastDismissedAtMs = 1_000_000L)
        assertFalse(BatteryOptimizationHelper.shouldPromptOnLaunch(dismissedWithinCooldown, appLocked = false, nowMs = 1_000_000L + 60_000L))
        assertTrue(
            BatteryOptimizationHelper.shouldPromptOnLaunch(
                dismissedWithinCooldown,
                appLocked = false,
                nowMs = 1_000_000L + 13L * 60L * 60L * 1000L
            )
        )

        assertNotNull(BatteryOptimizationHelper.detectOemBatteryHint("samsung"))
        assertNotNull(BatteryOptimizationHelper.detectOemBatteryHint("Xiaomi"))
        assertNull(BatteryOptimizationHelper.detectOemBatteryHint("Google"))
    }

    private fun makeUnitEmbedding(seed: Int): FloatArray {
        val v = FloatArray(128) { i ->
            val x = ((seed * 31 + i * 17) % 97) - 48
            x.toFloat()
        }
        var sumSq = 0.0
        for (f in v) sumSq += f * f
        val norm = kotlin.math.sqrt(sumSq).toFloat().coerceAtLeast(1e-6f)
        return FloatArray(128) { v[it] / norm }
    }

    @Test
    fun faceTransferPinBundleRoundTripWhitespaceArabicPinAndMultiAngleMerge() {
        val embA0 = makeUnitEmbedding(1)
        val embA1 = makeUnitEmbedding(2)
        val embA2 = makeUnitEmbedding(3)
        val embB0 = makeUnitEmbedding(10)

        val phoneAFaces = listOf(
            LocalFaceRecord(
                id = "face-phone-a-1",
                name = "أحمد الخليل",
                role = "توصيل / خدمات",
                createdAt = "2026-12-07 10:00:00",
                updatedAt = 2_000_000L,
                deleted = false,
                imageFile = "face_a1.jpg",
                embedding = embA0,
                extraEmbeddings = listOf(embA1, embA2),
                sampleQualities = listOf(88.5f, 72.0f, 64.5f)
            ),
            LocalFaceRecord(
                id = "face-phone-a-2",
                name = "سارة",
                role = "عائلة",
                createdAt = "2026-12-07 10:05:00",
                updatedAt = 2_100_000L,
                deleted = false,
                imageFile = "face_a2.jpg",
                embedding = embB0,
                extraEmbeddings = emptyList(),
                sampleQualities = listOf(91.0f)
            ),
            // Deleted tombstone must NOT be exported in PIN transfer bundle
            LocalFaceRecord(
                id = "face-deleted",
                name = "محذوف",
                role = "ضيف",
                createdAt = "2026-12-01 09:00:00",
                updatedAt = 2_500_000L,
                deleted = true,
                imageFile = "face_del.jpg",
                embedding = null
            )
        )

        // 1) Export using Eastern Arabic PIN digits ("١٢٣٤٥٦")
        val (exportOk, token) = FaceTransferEngine.exportBundlePure(
            records = phoneAFaces,
            pin = "١٢٣٤٥٦",
            imageB64Provider = { r -> if (r.id == "face-phone-a-1") "FAKEJPEGBASE64DATA==" else null }
        )
        assertTrue("Export must succeed", exportOk)
        assertTrue("Export must produce compact SDCF3 token", token.startsWith(FaceTransferEngine.BUNDLE_PREFIX_V3))
        val rawJsonLen = FaceTransferEngine.encodeBundleJson(phoneAFaces).length
        assertTrue("GZIP SDCF3 token must stay compact", token.length < rawJsonLen)

        // 2) Simulate WhatsApp / Telegram copy-paste mangling (Arabic prefix, newlines, spaces, RTL bidi marks)
        val mangled = "رمز نقل وجوه الباب:\r\n\u200F " +
            token.chunked(37).joinToString("\n  \u200B") +
            "\n\u200Eانسخه في التطبيق"

        // 3) Wrong PIN fails cleanly
        val wrongDec = FaceTransferEngine.decryptAndParseBundlePure(mangled, "999999")
        assertFalse("Wrong PIN must be rejected", wrongDec.ok)
        assertTrue("Wrong PIN must return Arabic error", wrongDec.errorMessage.contains("PIN"))

        // 4) Correct Western PIN ("123456") decrypts mangled bundle identically
        val dec = FaceTransferEngine.decryptAndParseBundlePure(mangled, "123456")
        assertTrue("Valid PIN must decrypt mangled SDCF3 bundle: ${dec.errorMessage}", dec.ok)
        assertEquals(2, dec.payloads.size) // deleted tombstone excluded
        val ahmedPayload = dec.payloads.first { it.record.id == "face-phone-a-1" }
        assertEquals("توصيل / خدمات", ahmedPayload.record.role)
        assertEquals(2, ahmedPayload.record.extraEmbeddings.size)
        assertEquals(3, ahmedPayload.record.sampleQualities.size)
        assertEquals("FAKEJPEGBASE64DATA==", ahmedPayload.imageB64)
        assertTrue(FaceTransferEngine.cosineSimilarityPure(embA0, ahmedPayload.record.embedding!!) > 0.9999f)

        // 5) Merge into Phone B which ALREADY has "احمد الخليل" (different UUID & normalized Alef, 1 duplicate angle + 1 unique angle)
        //    AND previously deleted "سارة" (newer tombstone -> must be RESTORED on explicit PIN import!)
        val embAUniqueOnPhoneB = makeUnitEmbedding(4)
        val phoneBExisting = listOf(
            LocalFaceRecord(
                id = "face-phone-b-99",
                name = "احمد الخليل",
                role = "عائلة",
                createdAt = "2026-12-06 08:00:00",
                updatedAt = 1_500_000L,
                deleted = false,
                imageFile = "face_b99.jpg",
                embedding = embA0.copyOf(), // duplicate of Phone A primary -> must NOT duplicate!
                extraEmbeddings = listOf(embAUniqueOnPhoneB),
                sampleQualities = listOf(80f, 77f)
            ),
            LocalFaceRecord(
                id = "face-phone-a-2",
                name = "سارة",
                role = "عائلة",
                createdAt = "2026-12-05 08:00:00",
                updatedAt = 9_999_999L, // newer tombstone on Phone B
                deleted = true,
                imageFile = "face_a2.jpg",
                embedding = null
            )
        )

        val mergeRes = FaceTransferEngine.mergeFaces(
            existing = phoneBExisting,
            incoming = dec.payloads,
            isExplicitPinImport = true,
            nowMs = 3_000_000L
        )
        val activeAfter = mergeRes.mergedRecords.filter { !it.deleted }
        assertEquals("Same-name person must merge without duplicating", 2, activeAfter.size)
        val mergedAhmed = activeAfter.first { FaceTransferEngine.normalizePersonName(it.name) == "احمد الخليل" }
        // Phone B had [embA0, embAUniqueOnPhoneB]; Phone A added [embA1, embA2] (embA0 deduped!) -> 4 total samples
        assertEquals(4, mergedAhmed.allEmbeddings().size)
        assertEquals(2, mergeRes.anglesAddedCount)
        assertEquals(1, mergeRes.addedCount) // Sara restored!
        assertEquals(1, mergeRes.updatedCount) // Ahmed updated + 2 angles merged!

        // 6) PC LAN Sync (`isExplicitPinImport = false`) returning NO extra_embeddings MUST NOT wipe Android's extra angles!
        val pcSyncPayload = listOf(
            IncomingFacePayload(
                record = mergedAhmed.copy(
                    updatedAt = 5_000_000L,
                    extraEmbeddings = emptyList(),
                    sampleQualities = emptyList()
                )
            )
        )
        val afterPcSync = FaceTransferEngine.mergeFaces(
            existing = mergeRes.mergedRecords,
            incoming = pcSyncPayload,
            isExplicitPinImport = false,
            nowMs = 5_100_000L
        )
        val ahmedAfterPc = afterPcSync.mergedRecords.first { it.id == mergedAhmed.id }
        assertEquals("PC LAN sync must NEVER wipe Android multi-angle embeddings", 4, ahmedAfterPc.allEmbeddings().size)
    }

    @Test
    fun legacySdcf2BundleRemainsBackwardCompatible() {
        val emb = makeUnitEmbedding(42)
        val rec = LocalFaceRecord(
            id = "legacy-f1",
            name = "خالد",
            role = "موثوق",
            createdAt = "2026-11-01 12:00:00",
            updatedAt = 1_000_000L,
            deleted = false,
            imageFile = "face_leg.jpg",
            embedding = emb
        )
        val plainJson = FaceTransferEngine.encodeBundleJson(listOf(rec)).toByteArray(Charsets.UTF_8)
        val legacyV2Token = SecurityCrypto.encryptPinBundle(plainJson, "654321", FaceTransferEngine.BUNDLE_PREFIX_V2)
        assertTrue(legacyV2Token.startsWith("SDCF2:"))

        val dec = FaceTransferEngine.decryptAndParseBundlePure(legacyV2Token, "654321")
        assertTrue("Legacy SDCF2 bundle must decrypt seamlessly", dec.ok)
        assertEquals(1, dec.payloads.size)
        assertEquals("خالد", dec.payloads.first().record.name)
    }

    @Test
    fun faceRecognitionMathSupportsUnlimitedSamplesDedupAndHybridCentroidMatching() {
        assertEquals(Int.MAX_VALUE, FaceRecognitionMath.MAX_FACE_SAMPLES)
        assertEquals(0.96f, FaceRecognitionMath.DUPLICATE_COSINE_THRESHOLD, 0.0001f)

        // Generate 45 distinct unit embeddings -> unlimited dedup merge keeps ALL 45 without 30-sample truncation!
        val base45 = (1..45).map { makeUnitEmbedding(100 + it) }
        val mergedAll = FaceTransferEngine.mergeEmbeddingsDeduplicated(
            existingPrimary = base45.first(),
            existingExtras = emptyList(),
            existingQualities = listOf(80f),
            incomingEmbeddings = base45.drop(1),
            incomingQualities = List(44) { 70f }
        )
        assertNotNull(mergedAll.primary)
        assertEquals(44, mergedAll.extras.size)
        assertEquals(45, mergedAll.qualities.size)

        // Near-identical vector (cosine > 0.96) must be skipped as duplicate
        val nearDup = FloatArray(128) { i -> base45[0][i] + if (i == 0) 0.01f else 0f }
        val nearDupNorm = FaceRecognitionMath.normalizeL2(nearDup)
        assertTrue(FaceRecognitionMath.cosineSimilarity(base45[0], nearDupNorm) > 0.96f)
        val dupRes = FaceTransferEngine.mergeEmbeddingsDeduplicated(
            existingPrimary = base45[0],
            existingExtras = emptyList(),
            existingQualities = listOf(75f),
            incomingEmbeddings = listOf(nearDupNorm),
            incomingQualities = listOf(75f)
        )
        assertEquals(0, dupRes.addedCount)
        assertEquals(1, dupRes.duplicateSkippedCount)

        // Quality-weighted centroid must tilt toward sharper sample
        val vSharp = FloatArray(128) { if (it == 0) 1f else 0f }
        val vBlurry = FloatArray(128) { if (it == 1) 1f else 0f }
        val centroid = FaceRecognitionMath.computeQualityWeightedCentroid(
            embeddings = listOf(vSharp, vBlurry),
            qualities = listOf(100f, 16f)
        )!!
        assertTrue(
            "Weighted centroid must lean closer to sharper sample (${centroid[0]} vs ${centroid[1]})",
            centroid[0] > centroid[1]
        )

        // Hybrid matcher: query matching person A's centroid+samples beats person B with strong positive margin
        val pA0 = FaceRecognitionMath.normalizeL2(FloatArray(128) { if (it == 0) 0.95f else if (it == 1) 0.31f else 0f })
        val pA1 = FaceRecognitionMath.normalizeL2(FloatArray(128) { if (it == 0) 0.95f else if (it == 1) -0.31f else 0f })
        val pB0 = FaceRecognitionMath.normalizeL2(FloatArray(128) { if (it == 2) 1f else 0f })
        val modelA = FaceModelVector(
            id = "a", name = "علي", role = "عائلة", imageUrl = null,
            embeddings = listOf(pA0, pA1), qualities = listOf(85f, 82f),
            centroid = FaceRecognitionMath.computeQualityWeightedCentroid(listOf(pA0, pA1), listOf(85f, 82f))
        )
        val modelB = FaceModelVector(
            id = "b", name = "عمر", role = "ضيف", imageUrl = null,
            embeddings = listOf(pB0), qualities = listOf(80f),
            centroid = pB0
        )
        // Intermediate frontal query (axis 0) aligns cleanly with A's centroid (~1.0) even though maxSim is 0.95
        val queryA = FloatArray(128) { if (it == 0) 1f else 0f }
        val match = FaceRecognitionMath.matchBestHybrid(queryA, listOf(modelA, modelB))!!
        assertEquals("علي", match.name)
        assertTrue("Centroid similarity (~1.0) should boost intermediate pose", match.centroidSim > 0.99f)
        assertTrue("Hybrid score should exceed 0.95", match.score > 0.95f)
        assertTrue("Top-1 vs Top-2 margin must be high", match.margin > 0.8f)
    }

    @Test
    fun faceLearningPercentScalesAcrossSamplesQualityAndDiversity() {
        assertEquals(0, FaceRecognitionMath.computeFaceLearningPercent(0, 80f, 1f))

        val pct1 = FaceRecognitionMath.computeFaceLearningPercent(1, avgQuality = 65f, diversityScore = 0f)
        assertTrue("1 sample should be ~30% (got $pct1)", pct1 in 26..35)

        val pct5 = FaceRecognitionMath.computeFaceLearningPercent(5, avgQuality = 65f, diversityScore = 0.72f)
        assertTrue("5 diverse samples should be ~60% (got $pct5)", pct5 in 55..67)

        val pct15 = FaceRecognitionMath.computeFaceLearningPercent(15, avgQuality = 75f, diversityScore = 0.85f)
        assertTrue("15+ diverse samples should be 90-100% (got $pct15)", pct15 in 89..100)

        val pct30 = FaceRecognitionMath.computeFaceLearningPercent(30, avgQuality = 90f, diversityScore = 0.95f)
        assertEquals(100, pct30)

        // Higher diversity + sharpness must outperform low diversity + low quality for same sample count
        val pct5Weak = FaceRecognitionMath.computeFaceLearningPercent(5, avgQuality = 20f, diversityScore = 0.1f)
        assertTrue("Diverse sharp samples ($pct5) must score higher than weak identical ones ($pct5Weak)", pct5 > pct5Weak)
    }

    @Test
    fun faceRolesSupportBuiltInCustomSanitizationAndEventExtraction() {
        assertEquals(listOf("عائلة", "موثوق", "ضيف", "جار", "توصيل / خدمات"), FaceRoles.BUILTIN_ROLES)
        assertTrue(FaceRoles.isBuiltIn("جار"))
        assertTrue(FaceRoles.isBuiltIn("توصيل / خدمات"))
        assertFalse(FaceRoles.isBuiltIn("طبيب العائلة"))
        assertEquals("طبيب العائلة", FaceRoles.sanitizeRole("  طبيب   العائلة  "))
        assertEquals("عائلة", FaceRoles.sanitizeRole("   "))

        val sampleFaces = listOf(
            FaceItem("1", "خليل", "عائلة", "", "", 3, 50),
            FaceItem("2", "سامي", "طبيب العائلة", "", "", 5, 65),
            FaceItem("3", "يوسف", "توصيل / خدمات", "", "", 2, 42)
        )
        val filters = FaceRoles.collectFilterRoles(sampleFaces)
        assertEquals("الكل", filters.first())
        assertTrue("Built-in roles included", "جار" in filters && "توصيل / خدمات" in filters)
        assertTrue("Custom role must be filterable", "طبيب العائلة" in filters)

        val evCustom = DoorEventItem(
            id = "e1", timestamp = "2026-12-07 12:00:00", kind = "face_known", severity = "info",
            title = "تم التعرف على: سامي (طبيب العائلة)", details = "وصل سامي (طبيب العائلة) أمام الباب (تطابق 88%)",
            snapshotUrl = null, videoUrl = null
        )
        val evDelivery = DoorEventItem(
            id = "e2", timestamp = "2026-12-07 12:10:00", kind = "face_known", severity = "info",
            title = "تم التعرف على: يوسف (توصيل / خدمات)", details = "وصل يوسف أمام الباب (تطابق 79%)",
            snapshotUrl = null, videoUrl = null
        )
        val evUnknown = DoorEventItem(
            id = "e3", timestamp = "2026-12-07 12:15:00", kind = "face_unknown", severity = "warning",
            title = "شخص مجهول أمام الباب", details = "وجه غير مسجل", snapshotUrl = null, videoUrl = null
        )
        assertEquals("طبيب العائلة", FaceRoles.extractRoleFromKnownEvent(evCustom))
        assertEquals("توصيل / خدمات", FaceRoles.extractRoleFromKnownEvent(evDelivery))
        assertNull(FaceRoles.extractRoleFromKnownEvent(evUnknown))
        assertEquals(listOf("الكل", "طبيب العائلة", "توصيل / خدمات"), FaceRoles.collectEventRoleFilters(listOf(evCustom, evDelivery, evUnknown)))
    }

    @Test
    fun activeCorrectionUnlearnsMisattributedSamplesWhilePreservingBaseGallery() {
        val embTarget = FloatArray(128) { if (it == 0) 1f else 0f }
        val embNear = FaceRecognitionMath.normalizeL2(FloatArray(128) { if (it == 0) 0.96f else if (it == 1) 0.28f else 0f })
        val embFar = FloatArray(128) { if (it == 5) 1f else 0f }

        val galleryBase = FaceSampleRecord(
            sampleId = "s_gal", imageFile = "gal.jpg", imageUrl = null, embedding = embTarget,
            qualityScore = 82f, createdAt = "2026-12-01 10:00:00", createdAtMs = 1_000L,
            source = FaceSampleRecord.SOURCE_GALLERY, isUserVerified = false
        )
        val verifiedOther = FaceSampleRecord(
            sampleId = "s_ver", imageFile = "ver.jpg", imageUrl = null, embedding = embTarget,
            qualityScore = 85f, createdAt = "2026-12-02 10:00:00", createdAtMs = 2_000L,
            source = FaceSampleRecord.SOURCE_CORRECTION, isUserVerified = true
        )
        val autoLinkedEvent = FaceSampleRecord(
            sampleId = "s_auto_ev", imageFile = "ae.jpg", imageUrl = null, embedding = embFar,
            qualityScore = 70f, createdAt = "2026-12-07 10:00:00", createdAtMs = 3_000L,
            source = FaceSampleRecord.SOURCE_AUTO_LEARN, sourceEventId = "ev_bad_1"
        )
        val autoLinkedMedia = FaceSampleRecord(
            sampleId = "s_auto_med", imageFile = "am.jpg", imageUrl = null, embedding = embFar,
            qualityScore = 70f, createdAt = "2026-12-07 10:01:00", createdAtMs = 4_000L,
            source = FaceSampleRecord.SOURCE_AUTO_LEARN, sourceMediaUrl = "/api/media/snapshots/snap_1.jpg?t=99"
        )
        val autoNearCosine = FaceSampleRecord(
            sampleId = "s_auto_cos", imageFile = "ac.jpg", imageUrl = null, embedding = embNear,
            qualityScore = 72f, createdAt = "2026-12-07 10:02:00", createdAtMs = 5_000L,
            source = FaceSampleRecord.SOURCE_SUGGESTION
        )
        val autoUnrelated = FaceSampleRecord(
            sampleId = "s_auto_far", imageFile = "af.jpg", imageUrl = null, embedding = embFar,
            qualityScore = 72f, createdAt = "2026-12-07 10:03:00", createdAtMs = 6_000L,
            source = FaceSampleRecord.SOURCE_AUTO_LEARN
        )
        val mediaUrls = setOf("/api/media/snapshots/snap_1.jpg")

        assertFalse("Gallery base sample must be preserved", ActiveCorrectionPolicy.shouldUnlearnSampleFromWrongPerson(galleryBase, "ev_bad_1", mediaUrls, embTarget))
        assertFalse("Unlinked verified sample must be preserved", ActiveCorrectionPolicy.shouldUnlearnSampleFromWrongPerson(verifiedOther, "ev_bad_1", mediaUrls, embTarget))
        assertTrue("Sample linked by eventId must be unlearned", ActiveCorrectionPolicy.shouldUnlearnSampleFromWrongPerson(autoLinkedEvent, "ev_bad_1", mediaUrls, embTarget))
        assertTrue("Sample linked by snapshot URL (ignoring query params) must be unlearned", ActiveCorrectionPolicy.shouldUnlearnSampleFromWrongPerson(autoLinkedMedia, "ev_bad_1", mediaUrls, embTarget))
        assertTrue("Auto/suggested sample with cosine >= 0.90 must be unlearned", ActiveCorrectionPolicy.shouldUnlearnSampleFromWrongPerson(autoNearCosine, "ev_bad_1", mediaUrls, embTarget))
        assertFalse("Unrelated distant auto-learned sample must stay", ActiveCorrectionPolicy.shouldUnlearnSampleFromWrongPerson(autoUnrelated, "ev_bad_1", mediaUrls, embTarget))
    }

    @Test
    fun activeCorrectionVerifiedPriorityAndContrastiveNegativesSeparateConfusedFaces() {
        // Two lookalike persons sharing axis 0, differing along axes 1 and 2
        val wrongBase = FaceRecognitionMath.normalizeL2(FloatArray(128) {
            when (it) { 0 -> 0.80f; 1 -> 0.60f; else -> 0f }
        })
        val correctBase = FaceRecognitionMath.normalizeL2(FloatArray(128) {
            when (it) { 0 -> 0.80f; 2 -> 0.60f; else -> 0f }
        })
        // Confusing side-angle query of Correct that initially leans slightly closer to Wrong
        val confusedAngle = FaceRecognitionMath.normalizeL2(FloatArray(128) {
            when (it) { 0 -> 0.86f; 1 -> 0.38f; 2 -> 0.34f; else -> 0f }
        })

        // BEFORE correction: Wrong erroneously absorbed a misattributed auto-learned sample near confusedAngle
        val wrongBefore = FaceModelVector(
            id = "wrong", name = "خالد", role = "عائلة", imageUrl = null,
            embeddings = listOf(wrongBase, confusedAngle), qualities = listOf(80f, 74f),
            centroid = FaceRecognitionMath.computeQualityWeightedCentroid(listOf(wrongBase, confusedAngle), listOf(80f, 74f))
        )
        val correctBefore = FaceModelVector(
            id = "correct", name = "أحمد", role = "عائلة", imageUrl = null,
            embeddings = listOf(correctBase), qualities = listOf(80f),
            centroid = correctBase
        )
        val matchBefore = FaceRecognitionMath.matchBestHybrid(confusedAngle, listOf(wrongBefore, correctBefore))!!
        assertEquals("Before correction, misattributed auto-sample makes Wrong win", "wrong", matchBefore.id)

        // AFTER active correction:
        // 1) Unlearn confusedAngle from Wrong & record it as a contrastive hard-negative for Wrong
        val wrongAfter = FaceModelVector(
            id = "wrong", name = "خالد", role = "عائلة", imageUrl = null,
            embeddings = listOf(wrongBase), qualities = listOf(80f),
            centroid = wrongBase,
            verifiedFlags = listOf(false),
            negativeEmbeddings = listOf(confusedAngle)
        )
        // 2) Add confusedAngle as a User-Verified correction sample on Correct (1.55x centroid weight + verified bonus)
        val correctEmbs = listOf(correctBase, confusedAngle)
        val correctQuals = listOf(80f, 80f)
        val correctFlags = listOf(false, true)
        val centroidVerified = FaceRecognitionMath.computeQualityWeightedCentroid(correctEmbs, correctQuals, correctFlags)!!
        val centroidPlain = FaceRecognitionMath.computeQualityWeightedCentroid(correctEmbs, correctQuals, listOf(false, false))!!
        assertTrue(
            "Verified 1.55x centroid must lean closer to verified sample than plain centroid",
            FaceRecognitionMath.cosineSimilarity(centroidVerified, confusedAngle) >
                FaceRecognitionMath.cosineSimilarity(centroidPlain, confusedAngle)
        )

        val correctAfter = FaceModelVector(
            id = "correct", name = "أحمد", role = "عائلة", imageUrl = null,
            embeddings = correctEmbs, qualities = correctQuals,
            centroid = centroidVerified,
            verifiedFlags = correctFlags
        )

        val (wrongScoreNoNeg, _, _) = FaceRecognitionMath.scorePersonHybrid(confusedAngle, wrongAfter.embeddings, wrongAfter.qualities, wrongAfter.centroid)
        val (wrongScoreWithNeg, _, _) = FaceRecognitionMath.scorePersonHybrid(
            confusedAngle, wrongAfter.embeddings, wrongAfter.qualities, wrongAfter.centroid,
            wrongAfter.verifiedFlags, wrongAfter.negativeEmbeddings
        )
        assertTrue(
            "Contrastive negative penalty must push down Wrong score ($wrongScoreWithNeg < $wrongScoreNoNeg)",
            wrongScoreWithNeg < wrongScoreNoNeg - 0.10f
        )

        val matchAfter = FaceRecognitionMath.matchBestHybrid(confusedAngle, listOf(wrongAfter, correctAfter))!!
        assertEquals("After active correction, Correct must win decisively", "correct", matchAfter.id)
        assertTrue("Winner score must be high (${matchAfter.score})", matchAfter.score >= 0.88f)
        assertTrue("Separation margin must be strong (${matchAfter.margin})", matchAfter.margin >= 0.20f)
    }

    @Test
    fun activeCorrectionReattributesEventsRecordingsAndTransfersVisitStatsAtomically() {
        val events = listOf(
            DoorEventItem(
                id = "ev_1", timestamp = "2026-12-07 10:15:00", kind = "face_known", severity = "info",
                title = "تم التعرف على: خالد (عائلة)", details = "تطابق 76%",
                snapshotUrl = "/api/media/snapshots/s1.jpg", videoUrl = "/api/media/recordings/r1.mp4",
                faceId = "wrong_id", personName = "خالد", personRole = "عائلة", suggestionId = "sug_stale"
            ),
            DoorEventItem(
                id = "ev_2_sibling", timestamp = "2026-12-07 10:15:05", kind = "face_unknown", severity = "warning",
                title = "شخص مجهول أمام الباب", details = "وجه غير مسجل",
                snapshotUrl = null, videoUrl = "/api/media/recordings/r1.mp4?t=12345"
            ),
            DoorEventItem(
                id = "ev_3_other", timestamp = "2026-12-07 14:30:00", kind = "face_known", severity = "info",
                title = "تم التعرف على: خالد (عائلة)", details = "زيارة صحيحة",
                snapshotUrl = "/api/media/snapshots/s_other.jpg", videoUrl = null,
                faceId = "wrong_id", personName = "خالد", personRole = "عائلة"
            )
        )

        val wrongStatsBefore = PersonAnalyticsEngine.computeVisitStats("wrong_id", "خالد", events)
        val correctStatsBefore = PersonAnalyticsEngine.computeVisitStats("correct_id", "سارة", events)
        assertEquals(2, wrongStatsBefore.totalVisits)
        assertEquals(0, correctStatsBefore.totalVisits)

        val (updatedEvents, updatedCount) = ActiveCorrectionPolicy.reattributeEventsPure(
            events = events,
            eventId = "ev_1",
            mediaUrls = setOf("/api/media/snapshots/s1.jpg", "/api/media/recordings/r1.mp4"),
            targetFaceId = "correct_id",
            targetName = "سارة",
            targetRole = "عائلة"
        )
        assertEquals("Target event + sibling sharing recording URL must both update", 2, updatedCount)

        val u1 = updatedEvents.first { it.id == "ev_1" }
        val u2 = updatedEvents.first { it.id == "ev_2_sibling" }
        val u3 = updatedEvents.first { it.id == "ev_3_other" }

        assertEquals("face_known", u1.kind)
        assertEquals("correct_id", u1.faceId)
        assertEquals("سارة", u1.personName)
        assertEquals("عائلة", u1.personRole)
        assertNull("Stale suggestionId must be cleared", u1.suggestionId)
        assertTrue(u1.title.contains("سارة"))

        assertEquals("face_known", u2.kind)
        assertEquals("info", u2.severity)
        assertEquals("correct_id", u2.faceId)
        assertEquals("سارة", u2.personName)

        assertEquals("wrong_id", u3.faceId)
        assertEquals("خالد", u3.personName)

        val wrongStatsAfter = PersonAnalyticsEngine.computeVisitStats("wrong_id", "خالد", updatedEvents)
        val correctStatsAfter = PersonAnalyticsEngine.computeVisitStats("correct_id", "سارة", updatedEvents)
        assertEquals("Misattributed visit removed from wrong person's stats", 1, wrongStatsAfter.totalVisits)
        assertEquals("Corrected visits transferred instantaneously to correct person's stats", 2, correctStatsAfter.totalVisits)
    }

    @Test
    fun onnxVisionMathPreservesLetterboxIoUChannelOrderAndUmeyamaAlignmentParity() {
        // 1. Verify letterbox + unletterbox round-trip across 5 diverse aspect ratios (IoU >= 0.99, well above 0.90!)
        val resolutions = listOf(
            1920f to 1080f,
            1280f to 720f,
            854f to 480f,
            1080f to 1920f,
            640f to 640f
        )
        for ((w, h) in resolutions) {
            val spec = OnnxVisionMath.computeLetterbox(w, h, detSize = 640)
            // Ground-truth face box in original image coordinates
            val gtX = w * 0.30f
            val gtY = h * 0.22f
            val gtW = w * 0.24f
            val gtH = h * 0.32f
            // Project GT box using independent exact aspect-preserving scale (genuinely tests roundToInt() drift!)
            val exactScale = kotlin.math.min(640f / w, 640f / h)
            val detCx = (gtX + gtW * 0.5f) * exactScale
            val detCy = (gtY + gtH * 0.5f) * exactScale
            val detBw = gtW * exactScale
            val detBh = gtH * exactScale

            assertTrue("Valid face center must lie inside letterbox region for ${w}x${h}", OnnxVisionMath.isInsideValidLetterboxRegion(detCx, detCy, spec))
            val mapped = OnnxVisionMath.unletterboxBox(detCx, detCy, detBw, detBh, spec)
            val iou = OnnxVisionMath.computeBoxIoU(gtX, gtY, gtW, gtH, mapped[0], mapped[1], mapped[2], mapped[3])
            assertTrue("Letterbox round-trip IoU for ${w}x${h} must be >= 0.99 (got $iou)", iou >= 0.99f)

            // Reject phantom detections falling deep inside padded margin
            if (spec.scaledH < 600) {
                assertFalse("Padded bottom region must be rejected", OnnxVisionMath.isInsideValidLetterboxRegion(100f, 620f, spec))
            }
        }

        // 2. Verify exact channel packing: YuNet = BGR [0..255] NCHW, SFace = RGB [0..255] NCHW
        // Pixel 0: R=10, G=20, B=30; Pixel 1: R=200, G=150, B=50
        val argbPixels = intArrayOf(
            (0xFF shl 24) or (10 shl 16) or (20 shl 8) or 30,
            (0xFF shl 24) or (200 shl 16) or (150 shl 8) or 50
        )
        val bgrBuf = java.nio.FloatBuffer.allocate(6)
        OnnxVisionMath.packArgbToBgrNchw(argbPixels, bgrBuf)
        assertEquals(30f, bgrBuf.get(0), 1e-5f)  // B0
        assertEquals(50f, bgrBuf.get(1), 1e-5f)  // B1
        assertEquals(20f, bgrBuf.get(2), 1e-5f)  // G0
        assertEquals(150f, bgrBuf.get(3), 1e-5f) // G1
        assertEquals(10f, bgrBuf.get(4), 1e-5f)  // R0
        assertEquals(200f, bgrBuf.get(5), 1e-5f) // R1

        val rgbBuf = java.nio.FloatBuffer.allocate(6)
        OnnxVisionMath.packArgbToRgbNchw(argbPixels, rgbBuf)
        assertEquals(10f, rgbBuf.get(0), 1e-5f)  // R0
        assertEquals(200f, rgbBuf.get(1), 1e-5f) // R1
        assertEquals(20f, rgbBuf.get(2), 1e-5f)  // G0
        assertEquals(150f, rgbBuf.get(3), 1e-5f) // G1
        assertEquals(30f, rgbBuf.get(4), 1e-5f)  // B0
        assertEquals(50f, rgbBuf.get(5), 1e-5f)  // B1

        // 3. Verify 2D Umeyama similarity transform recovers scaled + rotated + translated 5-point landmarks (< 0.01 px)
        val angleRad = Math.toRadians(18.0)
        val s = 2.4
        val cosA = kotlin.math.cos(angleRad) * s
        val sinA = kotlin.math.sin(angleRad) * s
        val shiftX = 320.0
        val shiftY = 140.0
        val srcLm = FloatArray(10)
        for (i in 0 until 5) {
            val rx = OnnxVisionMath.SFACE_REF_PTS_X[i].toDouble()
            val ry = OnnxVisionMath.SFACE_REF_PTS_Y[i].toDouble()
            srcLm[2 * i] = (cosA * rx - sinA * ry + shiftX).toFloat()
            srcLm[2 * i + 1] = (sinA * rx + cosA * ry + shiftY).toFloat()
        }
        val xf = OnnxVisionMath.computeUmeyama2D(srcLm)
        assertTrue("Umeyama transform must succeed", xf.valid)
        for (i in 0 until 5) {
            val sx = srcLm[2 * i]
            val sy = srcLm[2 * i + 1]
            val alignedX = xf.a * sx - xf.b * sy + xf.tx
            val alignedY = xf.b * sx + xf.a * sy + xf.ty
            assertEquals("Landmark $i X aligned", OnnxVisionMath.SFACE_REF_PTS_X[i], alignedX, 0.01f)
            assertEquals("Landmark $i Y aligned", OnnxVisionMath.SFACE_REF_PTS_Y[i], alignedY, 0.01f)
        }
    }

    @Test
    fun webViewRecoveryPolicyAutoRecoversOomAndFirstCrashWhileHaltingCrashLoops() {
        // OOM kill (didCrash == false) always recovers with a fresh WebView instance
        val (oomRecover, oomCount) = WebViewRecoveryPolicy.evaluateRendererGone(
            didCrash = false, nowMs = 100_000L, lastCrashAtMs = 95_000L, recentCrashCount = 1
        )
        assertTrue("OOM kill must auto-recover cleanly", oomRecover)
        assertEquals(0, oomCount)

        // First renderer crash recovers once
        val (crash1Recover, crash1Count) = WebViewRecoveryPolicy.evaluateRendererGone(
            didCrash = true, nowMs = 100_000L, lastCrashAtMs = 0L, recentCrashCount = 0
        )
        assertTrue("First renderer crash should auto-recover once", crash1Recover)
        assertEquals(1, crash1Count)

        // Second rapid crash within 20s stops auto-loop and switches to calm manual Retry state
        val (crash2Recover, crash2Count) = WebViewRecoveryPolicy.evaluateRendererGone(
            didCrash = true, nowMs = 108_000L, lastCrashAtMs = 100_000L, recentCrashCount = crash1Count
        )
        assertFalse("Repeated rapid crash must halt loop and show manual Retry", crash2Recover)
        assertEquals(2, crash2Count)

        // A crash well outside the 20s window resets the streak cleanly
        val (laterRecover, laterCount) = WebViewRecoveryPolicy.evaluateRendererGone(
            didCrash = true, nowMs = 150_000L, lastCrashAtMs = 108_000L, recentCrashCount = crash2Count
        )
        assertTrue("Crash after cooldown window resets streak", laterRecover)
        assertEquals(1, laterCount)
    }

    @Test
    fun instantMotionSchemeReturnsZeroDelaySnapAndExpressiveSchemeProvidesPhysicalSprings() {
        // 1. InstantMotionScheme must return SnapSpec(delay = 0) for ALL 6 spatial & effects slots
        val instantSpecs = listOf(
            InstantMotionScheme.defaultSpatialSpec<Float>(),
            InstantMotionScheme.fastSpatialSpec<Float>(),
            InstantMotionScheme.slowSpatialSpec<Float>(),
            InstantMotionScheme.defaultEffectsSpec<Float>(),
            InstantMotionScheme.fastEffectsSpec<Float>(),
            InstantMotionScheme.slowEffectsSpec<Float>()
        )
        instantSpecs.forEachIndexed { idx, spec ->
            assertTrue("InstantMotionScheme spec #$idx must be SnapSpec", spec is androidx.compose.animation.core.SnapSpec)
            assertEquals(0, (spec as androidx.compose.animation.core.SnapSpec).delay)
        }

        // 2. MotionPolicy selects Expressive by default and InstantMotionScheme when disableAnimations = true
        val expressive = MotionPolicy.resolveMotionScheme(disableAnimations = false)
        assertFalse("Default scheme must be Material 3 Expressive (not instant)", MotionPolicy.isInstant(expressive))
        assertTrue(
            "Expressive defaultSpatialSpec must be a physical SpringSpec",
            expressive.defaultSpatialSpec<Float>() is androidx.compose.animation.core.SpringSpec
        )
        assertTrue(
            "Expressive defaultEffectsSpec must be a critically-damped SpringSpec",
            expressive.defaultEffectsSpec<Float>() is androidx.compose.animation.core.SpringSpec
        )

        val instant = MotionPolicy.resolveMotionScheme(disableAnimations = true)
        assertTrue("disableAnimations=true must swap root to InstantMotionScheme", MotionPolicy.isInstant(instant))

        // 3. Reduced motion activates when either user Disable Animations OR system ANIMATOR_DURATION_SCALE==0 is set
        assertFalse(MotionPolicy.effectiveReducedMotion(userDisableAnimations = false, systemAnimatorScaleZero = false))
        assertTrue(MotionPolicy.effectiveReducedMotion(userDisableAnimations = true, systemAnimatorScaleZero = false))
        assertTrue(MotionPolicy.effectiveReducedMotion(userDisableAnimations = false, systemAnimatorScaleZero = true))
        assertTrue(MotionPolicy.effectiveReducedMotion(userDisableAnimations = true, systemAnimatorScaleZero = true))

        // 4. ServerConfig defaults disableAnimations to false and toggles cleanly
        val defaultCfg = ServerConfig(serverUrl = "https://192.168.1.2:8787", apiToken = "", safeHoldToOpen = false, alertsEnabled = true)
        assertFalse("disableAnimations must default to false", defaultCfg.disableAnimations)
        assertTrue(defaultCfg.copy(disableAnimations = true).disableAnimations)
    }

    @Test
    fun expressiveMotionStrictlySeparatesSpatialBounceFromCriticallyDampedEffects() {
        val expressive = MotionPolicy.resolveMotionScheme(disableAnimations = false)

        val spatialSpecs = listOf(
            AppMotion.defaultSpatial<Float>(expressive),
            AppMotion.fastSpatial<Float>(expressive),
            AppMotion.slowSpatial<Float>(expressive)
        )
        spatialSpecs.forEachIndexed { idx, spec ->
            assertTrue("Spatial spec #$idx must be SpringSpec", spec is androidx.compose.animation.core.SpringSpec)
            val spring = spec as androidx.compose.animation.core.SpringSpec
            assertTrue(
                "Expressive spatial spec #$idx must allow physical spring bounce (dampingRatio=${spring.dampingRatio} < 1.0f)",
                spring.dampingRatio < 1.0f
            )
            assertTrue("Spatial spec #$idx stiffness must be positive", spring.stiffness > 0f)
        }

        val effectsSpecs = listOf(
            AppMotion.defaultEffects<Float>(expressive),
            AppMotion.fastEffects<Float>(expressive),
            AppMotion.slowEffects<Float>(expressive)
        )
        effectsSpecs.forEachIndexed { idx, spec ->
            assertTrue("Effects spec #$idx must be SpringSpec", spec is androidx.compose.animation.core.SpringSpec)
            val spring = spec as androidx.compose.animation.core.SpringSpec
            assertTrue(
                "Expressive effects spec #$idx must be critically damped with ZERO overshoot (dampingRatio=${spring.dampingRatio} >= 1.0f)",
                spring.dampingRatio >= 1.0f
            )
        }

        val instant = MotionPolicy.resolveMotionScheme(disableAnimations = true)
        listOf(
            AppMotion.defaultSpatial<Float>(instant),
            AppMotion.fastSpatial<Float>(instant),
            AppMotion.slowSpatial<Float>(instant),
            AppMotion.defaultEffects<Float>(instant),
            AppMotion.fastEffects<Float>(instant),
            AppMotion.slowEffects<Float>(instant)
        ).forEachIndexed { idx, spec ->
            assertTrue("Instant AppMotion spec #$idx must be SnapSpec", spec is androidx.compose.animation.core.SnapSpec)
            assertEquals(0, (spec as androidx.compose.animation.core.SnapSpec).delay)
        }
    }

    @Test
    fun intentSecurityPolicyEnforcesAllowlistsAndRejectsForbiddenUriFlagsAndSpoofedBootActions() {
        // Confirm-door Intent validation
        assertEquals(
            "cellular",
            IntentSecurityPolicy.validateConfirmDoorPayload(
                action = IntentSecurityPolicy.ACTION_CONFIRM_DOOR_OPEN,
                reason = "cellular",
                flags = 0
            )
        )
        assertNull(
            "Wrong action must be rejected",
            IntentSecurityPolicy.validateConfirmDoorPayload(
                action = "android.intent.action.VIEW",
                reason = "cellular",
                flags = 0
            )
        )
        assertNull(
            "Arbitrary/spoofed reason string must be rejected",
            IntentSecurityPolicy.validateConfirmDoorPayload(
                action = IntentSecurityPolicy.ACTION_CONFIRM_DOOR_OPEN,
                reason = "spoofed_reason",
                flags = 0
            )
        )
        assertNull(
            "Forbidden FLAG_GRANT_READ_URI_PERMISSION must be rejected",
            IntentSecurityPolicy.validateConfirmDoorPayload(
                action = IntentSecurityPolicy.ACTION_CONFIRM_DOOR_OPEN,
                reason = "locked",
                flags = IntentSecurityPolicy.FLAG_GRANT_READ_URI_PERMISSION
            )
        )

        // Notification navigation Intent validation — verify EVERY real NotificationNavTarget resolves cleanly!
        NotificationNavTarget.entries.forEach { target ->
            val validated = IntentSecurityPolicy.validateNotificationNavPayload(
                action = "${IntentSecurityPolicy.ACTION_NOTIFICATION_NAV_PREFIX}${target.name}",
                page = target.pageKey,
                securityTab = target.securityTabKey,
                flags = 0,
                settingsTab = target.settingsTabKey
            )
            assertNotNull("NotificationNavTarget.${target.name} must pass validation", validated)
            assertTrue("Page ${target.pageKey} must match real AppPage", AppPage.entries.any { it.name == validated!!.first })
            if (target.securityTabKey != null) {
                assertTrue(
                    "Sub-tab ${target.securityTabKey} must match real SecurityHubTab",
                    SecurityHubTab.entries.any { it.name == validated!!.second }
                )
            }
            if (target.settingsTabKey != null) {
                assertTrue(
                    "Settings sub-tab ${target.settingsTabKey} must match real SettingsTab",
                    SettingsTab.entries.any { it.name == validated!!.third }
                )
            }
        }
        assertNull(
            "Unknown page must be rejected",
            IntentSecurityPolicy.validateNotificationNavPayload(
                action = "${IntentSecurityPolicy.ACTION_NOTIFICATION_NAV_PREFIX}EVIL",
                page = "ADMIN_SHELL",
                securityTab = null,
                flags = 0
            )
        )
        assertNull(
            "Unknown security sub-tab must be rejected",
            IntentSecurityPolicy.validateNotificationNavPayload(
                action = "${IntentSecurityPolicy.ACTION_NOTIFICATION_NAV_PREFIX}SEC",
                page = "SECURITY_HUB",
                securityTab = "INVALID_TAB",
                flags = 0
            )
        )
        assertNull(
            "Notification nav with URI grant flags must be rejected",
            IntentSecurityPolicy.validateNotificationNavPayload(
                action = "${IntentSecurityPolicy.ACTION_NOTIFICATION_NAV_PREFIX}EVENTS",
                page = "EVENTS",
                securityTab = null,
                flags = IntentSecurityPolicy.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        )
        assertNull(
            "Recents history replay (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) must be rejected for confirm-door",
            IntentSecurityPolicy.validateConfirmDoorPayload(
                action = IntentSecurityPolicy.ACTION_CONFIRM_DOOR_OPEN,
                reason = "locked",
                flags = IntentSecurityPolicy.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            )
        )
        assertNull(
            "Recents history replay (FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) must be rejected for notification nav",
            IntentSecurityPolicy.validateNotificationNavPayload(
                action = "${IntentSecurityPolicy.ACTION_NOTIFICATION_NAV_PREFIX}EVENTS",
                page = "EVENTS",
                securityTab = null,
                flags = IntentSecurityPolicy.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            )
        )

        // BootReceiver protected-action validation
        assertTrue(IntentSecurityPolicy.isProtectedBootAction(IntentSecurityPolicy.ACTION_BOOT_COMPLETED))
        assertTrue(IntentSecurityPolicy.isProtectedBootAction(IntentSecurityPolicy.ACTION_MY_PACKAGE_REPLACED))
        assertFalse(
            "Non-protected OEM QUICKBOOT_POWERON must be rejected to prevent third-party spoofing",
            IntentSecurityPolicy.isProtectedBootAction("android.intent.action.QUICKBOOT_POWERON")
        )
    }

    @Test
    fun webViewBridgeSecurityPolicyConfinesOriginBlocksExternalFramesAndSanitizesPayloads() {
        val localBridge = "http://127.0.0.1:41982"
        val lanServer = "https://192.168.1.100:8787"

        // Trusted base URLs (zero-DNS pure syntax + rejects userInfo@host & public cleartext HTTP)
        assertTrue(WebViewBridgeSecurityPolicy.isTrustedBridgeBaseUrl(localBridge))
        assertTrue(WebViewBridgeSecurityPolicy.isTrustedBridgeBaseUrl(lanServer))
        assertFalse(WebViewBridgeSecurityPolicy.isTrustedBridgeBaseUrl("http://192.168.1.100:8787"))
        assertFalse(WebViewBridgeSecurityPolicy.isTrustedBridgeBaseUrl("http://evil.com@127.0.0.1:41982"))
        assertFalse(WebViewBridgeSecurityPolicy.isTrustedBridgeBaseUrl("file:///etc/passwd"))

        // Navigation confinement (exact origin only — rejects about:blank, userInfo@host, cross-origin, schemes)
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("http://127.0.0.1:41982/index.html", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("about:blank", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("http://evil.com@127.0.0.1:41982/", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("http://127.0.0.1:9999/", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("https://attacker.example/phish", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("file:///data/data/com.example.smartdoorcam/files", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("javascript:alert(1)", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedNavigationUrl("intent://scan/#Intent;end", localBridge))

        // Subresource & third-party iframe confinement (rejects data:, blob:, about:blank, content://, cross-origin)
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedSubresourceUrl("http://127.0.0.1:41982/api/webrtc/offer", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedSubresourceUrl("blob:http://127.0.0.1:41982/uuid", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedSubresourceUrl("data:text/html,<script>AndroidBridge.onState('{}')</script>", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedSubresourceUrl("https://cdn.attacker.example/frame.html", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedSubresourceUrl("content://com.example.smartdoorcam.fileprovider/shared_media/a.jpg", localBridge))

        // Document URL & Permission origin verification (strict exact origin — rejects data:text/html & about:blank)
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedDocumentUrl("http://127.0.0.1:41982/", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedDocumentUrl("data:text/html,<h1>spoof</h1>", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedDocumentUrl("about:blank", localBridge))
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedPermissionOrigin("http://127.0.0.1:41982/", localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedPermissionOrigin("https://evil.example/", localBridge))

        // Inline script JSON breakout escaping
        val escaped = WebViewBridgeSecurityPolicy.escapeInlineScriptJson("{\"t\":\"</script><!--\u2028\u2029\"}")
        assertFalse(escaped.contains("</script>"))
        assertFalse(escaped.contains("<!--"))
        assertFalse(escaped.contains("\u2028"))
        assertFalse(escaped.contains("\u2029"))

        // Bridge payload sanitization
        assertTrue(WebViewBridgeSecurityPolicy.isWithinStateJsonLimit("{\"connected\":true}"))
        assertFalse(WebViewBridgeSecurityPolicy.isWithinStateJsonLimit("x".repeat(WebViewBridgeSecurityPolicy.MAX_STATE_JSON_CHARS + 1)))
        assertEquals("snapshot_ok", WebViewBridgeSecurityPolicy.sanitizeActionKind("snapshot_ok"))
        assertEquals("record_saved", WebViewBridgeSecurityPolicy.sanitizeActionKind("RECORD_SAVED"))
        assertNull(WebViewBridgeSecurityPolicy.sanitizeActionKind("exec_shell"))
        assertEquals("hello world", WebViewBridgeSecurityPolicy.sanitizeActionMessage("hello\r\nworld\u0000"))
        assertEquals(WebViewBridgeSecurityPolicy.MAX_ACTION_MESSAGE_CHARS, WebViewBridgeSecurityPolicy.sanitizeActionMessage("a".repeat(500)).length)
        assertEquals("warn", WebViewBridgeSecurityPolicy.sanitizeLevel("bogus_level"))
        assertEquals("webrtc", WebViewBridgeSecurityPolicy.sanitizeMode("invalid_mode", "webrtc"))
    }

    @Test
    fun webViewVirtualPlayerDocumentEliminatesDataUrl403WhileBlockingUntrustedOrigins() {
        val localBridge = "http://127.0.0.1:41982"
        val lanServer = "https://192.168.1.100:8787"
        val defaultHttps = "https://home.example.com:443"
        val nonce = "0123456789abcdef0123456789abcdef"

        // 1. Virtual player document URL construction (canonical port + strict hex nonce + trusted origin only)
        val localDoc = WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl(localBridge, nonce)
        assertEquals("http://127.0.0.1:41982/__sdc_player_$nonce.html", localDoc)
        assertTrue("Virtual doc URL must satisfy AndroidBridge document origin check", WebViewBridgeSecurityPolicy.isAllowedDocumentUrl(localDoc, localBridge))

        val lanDoc = WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl(lanServer, nonce)
        assertEquals("https://192.168.1.100:8787/__sdc_player_$nonce.html", lanDoc)
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedDocumentUrl(lanDoc, lanServer))

        val httpsDoc = WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl(defaultHttps, nonce)
        assertEquals("https://home.example.com/__sdc_player_$nonce.html", httpsDoc)

        val ipv6Bridge = "http://[::1]:41982"
        val ipv6Doc = WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl(ipv6Bridge, nonce)
        assertEquals("http://[::1]:41982/__sdc_player_$nonce.html", ipv6Doc)

        // Untrusted origins, invalid ports & malformed nonces rejected
        assertNull(WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl("http://192.168.1.100:8787", nonce))
        assertNull(WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl("http://evil@127.0.0.1:41982", nonce))
        assertNull(WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl("http://127.0.0.1:70000", nonce))
        assertNull(WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl(localBridge, "short"))
        assertNull(WebViewBridgeSecurityPolicy.buildVirtualPlayerDocumentUrl(localBridge, "../etc/passwd123456"))

        // Strict virtual document URL pinning for AndroidBridge callbacks
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl(localDoc, localDoc, localBridge))
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl(lanDoc, lanDoc, lanServer))
        assertTrue(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl("https://home.example.com/__sdc_player_$nonce.html", httpsDoc, defaultHttps))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl("$localBridge/", localDoc, localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl("$lanServer/other-app", lanDoc, lanServer))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl("$localDoc?x=1", localDoc, localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl("$localDoc#frag", localDoc, localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl("data:text/html;charset=utf-8;base64,PGh0bWw+", localDoc, localBridge))
        assertFalse(WebViewBridgeSecurityPolicy.isAllowedVirtualDocumentUrl("about:blank", localDoc, localBridge))

        // 2. Main-frame non-gesture non-redirect GET for exact virtual player URL serves in-memory HTML (prevents ERR_HTTP_RESPONSE_CODE_FAILURE)
        assertEquals(
            WebViewInterceptDecision.SERVE_VIRTUAL_PLAYER_HTML,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = localDoc,
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = true,
                hasGesture = false,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.SERVE_VIRTUAL_PLAYER_HTML,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = lanDoc,
                expectedBaseUrl = lanServer,
                virtualPlayerDocumentUrl = lanDoc,
                isForMainFrame = true,
                hasGesture = false,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.SERVE_VIRTUAL_PLAYER_HTML,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = ipv6Doc,
                expectedBaseUrl = ipv6Bridge,
                virtualPlayerDocumentUrl = ipv6Doc,
                isForMainFrame = true,
                hasGesture = false,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.SERVE_VIRTUAL_PLAYER_HTML,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = "https://home.example.com/__sdc_player_$nonce.html",
                expectedBaseUrl = defaultHttps,
                virtualPlayerDocumentUrl = httpsDoc,
                isForMainFrame = true,
                hasGesture = false,
                method = "GET"
            )
        )

        // 3. Subresource / gesture / redirect / POST / query / fragment hits against virtual doc URL return EMPTY_204 (e.g. img.src = '')
        assertEquals(
            WebViewInterceptDecision.EMPTY_204,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = localDoc,
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = false,
                hasGesture = false,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.EMPTY_204,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = localDoc,
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = true,
                hasGesture = true,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.EMPTY_204,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = localDoc,
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = true,
                hasGesture = false,
                method = "GET",
                isRedirect = true
            )
        )
        assertEquals(
            WebViewInterceptDecision.EMPTY_204,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = localDoc,
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = true,
                hasGesture = false,
                method = "POST"
            )
        )
        for (mutatedDoc in listOf("$localDoc?injected=1", "$localDoc?", "$localDoc#frag")) {
            assertEquals(
                "Mutated virtual doc URL must return EMPTY_204: $mutatedDoc",
                WebViewInterceptDecision.EMPTY_204,
                WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                    requestUrl = mutatedDoc,
                    expectedBaseUrl = localBridge,
                    virtualPlayerDocumentUrl = localDoc,
                    isForMainFrame = true,
                    hasGesture = false,
                    method = "GET"
                )
            )
        }

        // 4. Non-player same-origin main-frame documents stay strictly BLOCK_403 (only virtual player may mount in main frame!)
        assertEquals(
            WebViewInterceptDecision.BLOCK_403,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = "$localBridge/index.html",
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = true,
                hasGesture = false,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.BLOCK_403,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = "$lanServer/",
                expectedBaseUrl = lanServer,
                virtualPlayerDocumentUrl = lanDoc,
                isForMainFrame = true,
                hasGesture = false,
                method = "GET"
            )
        )

        // 5. Favicon returns EMPTY_204; same-origin subresource WebRTC & media APIs pass through
        assertEquals(
            WebViewInterceptDecision.EMPTY_204,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = "$localBridge/favicon.ico",
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = false,
                hasGesture = false,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.PASS_THROUGH_TRUSTED_ORIGIN,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = "$localBridge/api/webrtc/config",
                expectedBaseUrl = localBridge,
                virtualPlayerDocumentUrl = localDoc,
                isForMainFrame = false,
                hasGesture = false,
                method = "GET"
            )
        )
        assertEquals(
            WebViewInterceptDecision.PASS_THROUGH_TRUSTED_ORIGIN,
            WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                requestUrl = "$lanServer/api/live.mjpeg?t=123",
                expectedBaseUrl = lanServer,
                virtualPlayerDocumentUrl = lanDoc,
                isForMainFrame = false,
                hasGesture = false,
                method = "GET"
            )
        )

        // 6. All data:, blob:, file://, content://, javascript:, intent://, about:blank, wrong-port, userInfo@host, and external origins stay BLOCK_403 (both main-frame AND subresource/iframe!)
        val blockedUrls = listOf(
            "data:text/html;charset=utf-8;base64,PGh0bWw+",
            "data:text/html,<script>AndroidBridge.onState('{}')</script>",
            "blob:http://127.0.0.1:41982/uuid-1",
            "file:///data/data/com.example.smartdoorcam/files/secret",
            "content://com.example.smartdoorcam.fileprovider/shared_media/a.jpg",
            "javascript:alert(1)",
            "intent://scan/#Intent;end",
            "about:blank",
            "http://127.0.0.1:9999/api/webrtc/config",
            "http://evil.com@127.0.0.1:41982/__sdc_player_$nonce.html",
            "https://attacker.example/frame.html"
        )
        for (badUrl in blockedUrls) {
            for (mainFrame in listOf(true, false)) {
                assertEquals(
                    "Untrusted URL must be blocked with 403 (mainFrame=$mainFrame): $badUrl",
                    WebViewInterceptDecision.BLOCK_403,
                    WebViewBridgeSecurityPolicy.evaluateInterceptRequest(
                        requestUrl = badUrl,
                        expectedBaseUrl = localBridge,
                        virtualPlayerDocumentUrl = localDoc,
                        isForMainFrame = mainFrame,
                        hasGesture = false,
                        method = "GET"
                    )
                )
            }
        }
    }

    @Test
    fun logRedactionPolicyScrubsSecretsAndDefaultCredentialsContainZeroEmbeddedSecrets() {
        val raw = "GET https://192.168.1.55:8787/api/test?token=mySecretTok123 Authorization: Bearer abcdef123456 " +
            "Authorization: Basic dXNlcjpwYXNz " +
            "{\"access_secret\":\"jsonSecretVal99\",\"pin\":\"654321\",\"credential\":\"turnPassXYZ\"} " +
            "Cookie: sdc_session=cookieSecret777 SDCF3:QmFzZTY0U2VjcmV0UGF5bG9hZA== user@example.com"
        val clean = LogRedactionPolicy.redact(raw, maxLen = 500)
        assertFalse("Bearer token must be redacted: $clean", clean.contains("abcdef123456"))
        assertFalse("Basic auth must be redacted: $clean", clean.contains("dXNlcjpwYXNz"))
        assertFalse("Query token must be redacted: $clean", clean.contains("mySecretTok123"))
        assertFalse("JSON access_secret must be redacted: $clean", clean.contains("jsonSecretVal99"))
        assertFalse("JSON pin must be redacted: $clean", clean.contains("654321"))
        assertFalse("JSON TURN credential must be redacted: $clean", clean.contains("turnPassXYZ"))
        assertFalse("Session cookie must be redacted: $clean", clean.contains("cookieSecret777"))
        assertFalse("SDCF3 bundle must be redacted: $clean", clean.contains("QmFzZTY0U2VjcmV0UGF5bG9hZA"))
        assertFalse("Email must be redacted: $clean", clean.contains("user@example.com"))
        assertFalse("Private LAN IP must be redacted: $clean", clean.contains("192.168.1.55"))

        // Zero hardcoded secrets in default credentials
        val freshCreds = TuyaCredentials()
        assertFalse("Default TuyaCredentials must never be pre-configured", freshCreds.isConfigured())
        assertTrue(freshCreds.accessId.isEmpty())
        assertTrue(freshCreds.accessSecret.isEmpty())
        assertTrue(freshCreds.uid.isEmpty())
        assertTrue(freshCreds.deviceId.isEmpty())
        assertTrue(freshCreds.openSceneId.isEmpty())
    }

    @Test
    fun tuyaAlarmSnapshotProtocolParsesV5AndV3DecryptsAesCbcAndBlocksSsrf() {
        // 1. Parse real Tuya v5.0 initiative_message Base64 JSON: files=[[bucket, objectPath, aesKey, expireTs]]
        val v5Json = """{"v":"5.0","cost_time":"412","cmd":"ipc_motion","type":"image","with":"resource","alarm":true,"time":1796712795,"files":[["ty-eu-storage30-pic","/a1b2c3-dev/detect/1796712795.jpeg","0123456789abcdef","1796799195"]]}"""
        val v5B64 = Base64.getEncoder().encodeToString(v5Json.toByteArray(Charsets.UTF_8))
        val parsedV5 = TuyaAlarmSnapshotProtocol.parseAlarmPayload(v5B64)
        assertNotNull("v5.0 Base64 initiative_message must parse", parsedV5)
        assertEquals("ipc_motion", parsedV5!!.cmd)
        assertEquals(1796712795L, parsedV5.eventTimeSec)
        val v5Ref = requireNotNull(parsedV5.encryptedRef)
        assertEquals("ty-eu-storage30-pic", v5Ref.bucket)
        assertEquals("/a1b2c3-dev/detect/1796712795.jpeg", v5Ref.objectPath)
        assertEquals("0123456789abcdef", v5Ref.aesKey)
        assertEquals(1796799195L, v5Ref.expireTsSec)

        // 2. Parse legacy v3.0 Base64 JSON: top-level bucket + files=[[objectPath, aesKey]]
        val v3Json = """{"v":"3.0","bucket":"ty-eu-storage30-pic","files":[["/dev99/detect/1696867135.jpeg","f9620f6773750886"]]}"""
        val v3B64 = Base64.getEncoder().encodeToString(v3Json.toByteArray(Charsets.UTF_8))
        val parsedV3 = TuyaAlarmSnapshotProtocol.parseAlarmPayload(v3B64)
        val v3Ref = requireNotNull(parsedV3?.encryptedRef)
        assertEquals("ty-eu-storage30-pic", v3Ref.bucket)
        assertEquals("/dev99/detect/1696867135.jpeg", v3Ref.objectPath)
        assertEquals("f9620f6773750886", v3Ref.aesKey)

        // 3. Synthetic Tuya 64-byte header + AES-128-CBC encrypted JPEG round-trip
        val fakeJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
            0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
            0xFF.toByte(), 0xD9.toByte()
        )
        val aesKey = "0123456789abcdef"
        val iv = SecurityCrypto.randomBytes(16)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey.toByteArray(Charsets.UTF_8), "AES"), javax.crypto.spec.IvParameterSpec(iv))
        val ct = cipher.doFinal(fakeJpeg)
        val tuyaEncryptedFile = ByteArray(64 + ct.size)
        // Version prefix bytes [0..3], IV at bytes [4..19], reserved [20..63], ciphertext [64..]
        System.arraycopy(iv, 0, tuyaEncryptedFile, 4, 16)
        System.arraycopy(ct, 0, tuyaEncryptedFile, 64, ct.size)

        val decrypted = TuyaAlarmSnapshotProtocol.decryptTuyaEncryptedImage(tuyaEncryptedFile, aesKey)
        assertNotNull("Valid Tuya 64-byte AES-128-CBC image must decrypt cleanly", decrypted)
        assertArrayEquals(fakeJpeg, decrypted)
        assertNull("Wrong AES key must fail magic/padding validation", TuyaAlarmSnapshotProtocol.decryptTuyaEncryptedImage(tuyaEncryptedFile, "wrongkey12345678"))
        assertArrayEquals("Plaintext JPEG must pass through untouched", fakeJpeg, TuyaAlarmSnapshotProtocol.decryptTuyaEncryptedImage(fakeJpeg, aesKey))

        // 4. Movement-configs path builder & injection/traversal rejection
        val paths = TuyaAlarmSnapshotProtocol.buildMovementConfigsPaths("bf0000000000000000test", "ty-eu-storage30-pic", "/dev/detect/1.jpeg")
        assertEquals(2, paths.size)
        assertEquals("/v1.0/devices/bf0000000000000000test/movement-configs?bucket=ty-eu-storage30-pic&file_path=/dev/detect/1.jpeg", paths[0])
        assertTrue(paths[1].contains("file_path=%2Fdev%2Fdetect%2F1.jpeg"))
        assertTrue("Path traversal must be rejected", TuyaAlarmSnapshotProtocol.buildMovementConfigsPaths("bf0000000000000000test", "ty-eu-storage30-pic", "/../etc/passwd").isEmpty())
        assertTrue("Query injection must be rejected", TuyaAlarmSnapshotProtocol.buildMovementConfigsPaths("bf0000000000000000test", "bad&bucket", "/a.jpg").isEmpty())

        // 5. API response URL extraction blocks HTTP & private-IP SSRF
        assertEquals(
            "https://ty-eu-storage30-pic.s3.eu-central-1.amazonaws.com/a.jpeg?sig=1",
            TuyaAlarmSnapshotProtocol.extractHttpsUrlFromApiResponse(
                """{"success":true,"result":"https://ty-eu-storage30-pic.s3.eu-central-1.amazonaws.com/a.jpeg?sig=1"}"""
            )
        )
        assertNull(TuyaAlarmSnapshotProtocol.extractHttpsUrlFromApiResponse("""{"success":true,"result":"http://127.0.0.1/secret"}"""))
        assertNull(TuyaAlarmSnapshotProtocol.extractHttpsUrlFromApiResponse("""{"success":true,"result":"https://192.168.1.1/admin"}"""))

        // 6. DoorbellCallEngine decodes Base64 v5.0 initiative_message inside BOTH status[] and devicePropertyMessage properties[]!
        val dbV5Json = """{"v":"5.0","cmd":"ipc_doorbell","type":"image","alarm":true,"time":1796712800,"files":[["ty-eu-storage30-pic","/dev/ring/1.jpeg","0123456789abcdef","1796799200"]]}"""
        val dbV5B64 = Base64.getEncoder().encodeToString(dbV5Json.toByteArray(Charsets.UTF_8))
        val propMsg = """{"bizCode":"devicePropertyMessage","bizData":{"devId":"bf0000000000000000test","properties":[{"code":"initiative_message","time":1796712800123,"value":"$dbV5B64"}]}}"""
        val parsedDb = DoorbellCallEngine.parsePulsarBusinessPayload(propMsg, targetDeviceId = "bf0000000000000000test", fallbackEventId = "m1")
        assertNotNull("devicePropertyMessage properties[] Base64 initiative_message must parse", parsedDb)
        assertEquals("Base64 ipc_doorbell must classify as DOORBELL (not MOTION)", PulsarEventKind.DOORBELL, parsedDb!!.kind)
        assertEquals("ty-eu-storage30-pic", parsedDb.alarmPayload?.encryptedRef?.bucket)

        val motPropMsg = """{"bizCode":"devicePropertyMessage","bizData":{"devId":"bf0000000000000000test","propertiesList":[{"code":"initiative_message","time":1796712795000,"value":"$v5B64"}]}}"""
        val parsedMot = DoorbellCallEngine.parsePulsarBusinessPayload(motPropMsg, targetDeviceId = "bf0000000000000000test", fallbackEventId = "m2")
        assertNotNull("propertiesList[] Base64 ipc_motion must parse", parsedMot)
        assertEquals(PulsarEventKind.MOTION, parsedMot!!.kind)
        assertEquals("/a1b2c3-dev/detect/1796712795.jpeg", parsedMot.alarmPayload?.encryptedRef?.objectPath)

        // 7. Permanent permission & quota error classification & capability cache TTL eviction
        assertTrue(TuyaAlarmSnapshotProtocol.isPermanentPermissionError(28841106))
        assertTrue(TuyaAlarmSnapshotProtocol.isPermanentPermissionError(1106))
        assertFalse(TuyaAlarmSnapshotProtocol.isPermanentPermissionError(1004))
        assertFalse(TuyaAlarmSnapshotProtocol.isPermanentPermissionError(0))
        assertTrue(TuyaAlarmSnapshotProtocol.isQuotaError(28841004))
        assertTrue(TuyaAlarmSnapshotProtocol.isQuotaError(28841002))
        assertTrue(TuyaAlarmSnapshotProtocol.isQuotaError(28841006))
        assertFalse(TuyaAlarmSnapshotProtocol.isQuotaError(28841106))
        assertFalse(TuyaAlarmSnapshotProtocol.isQuotaError(0))

        val testCreds = TuyaCredentials(
            endpoint = "https://openapi.tuyaeu.com",
            accessId = "acc123456",
            accessSecret = "sec123456789012345678901234",
            uid = "u1",
            deviceId = "bf0000000000000000test"
        )
        TuyaAlarmSnapshotClient.clearCapabilityCache()
        TuyaAlarmSnapshotClient.markFeatureUnsupported(testCreds, "movement_configs", nowMs = 1_000_000L)
        assertTrue(TuyaAlarmSnapshotClient.isFeatureUnsupportedForTests(testCreds, "movement_configs", nowMs = 1_000_000L + 60_000L))
        assertFalse(TuyaAlarmSnapshotClient.isFeatureUnsupportedForTests(testCreds, "movement_configs", nowMs = 1_000_000L + 25L * 3_600_000L))

        // 8. Strict freshness & expiry guard for shadow-fetched alarm snapshots (never misidentifies stale visitor!)
        val nowMs = 1_796_720_000_000L
        assertTrue(TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(nowMs - 10_000L, nowMs - 8_000L, (nowMs / 1000L) + 3600L, nowMs))
        assertFalse("Hours-old shadow snapshot must be rejected", TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(nowMs - 3_600_000L, nowMs - 2_000L, 0L, nowMs))
        assertFalse("Snapshot older than expected trigger - 10s must be rejected", TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(nowMs - 30_000L, nowMs - 5_000L, 0L, nowMs))
        assertFalse("Expired snapshot must be rejected", TuyaAlarmSnapshotProtocol.isFreshShadowCandidate(nowMs - 5_000L, nowMs - 5_000L, (nowMs / 1000L) - 1L, nowMs))
        assertTrue(TuyaAlarmSnapshotProtocol.isDoorbellPayload("doorbell_pic", parsedV5))
        assertFalse(TuyaAlarmSnapshotProtocol.isDoorbellPayload("initiative_message", parsedV5))

        // 9. Strict allowlist path validation, plaintext JSON whitespace preservation, SSRF edge cases & crypto variants
        assertNull("Percent-encoded traversal rejected", TuyaAlarmSnapshotProtocol.sanitizeObjectPath("/%2e%2e/secret.jpg"))
        assertNull("Percent-encoded query smuggling rejected", TuyaAlarmSnapshotProtocol.sanitizeObjectPath("/a%26foo=bar.jpg"))
        assertNull("Double slash rejected", TuyaAlarmSnapshotProtocol.sanitizeObjectPath("//bucket/a.jpg"))
        assertEquals("""{"cmd": "hello world"}""", TuyaAlarmSnapshotProtocol.tryDecodeBase64Json("""{"cmd": "hello world"}"""))

        assertNotNull("Legitimate fc* domain must NOT be blocked as IPv6 ULA", DoorbellCallEngine.sanitizeSnapshotUrl("https://fcdn.tuyaeu.com/img.jpg"))
        assertNull("Non-443 port must be blocked", DoorbellCallEngine.sanitizeSnapshotUrl("https://images.tuyaeu.com:8443/img.jpg"))
        assertNull("IPv4-mapped IPv6 loopback must be blocked", DoorbellCallEngine.sanitizeSnapshotUrl("https://[::ffff:127.0.0.1]/img.jpg"))
        assertNull("Decimal IPv4 loopback must be blocked", DoorbellCallEngine.sanitizeSnapshotUrl("https://2130706433/img.jpg"))
        assertNull("Hex IPv4 loopback must be blocked", DoorbellCallEngine.sanitizeSnapshotUrl("https://0x7f000001/img.jpg"))

        // PNG magic + 16-byte IV prefix + 32-hex AES key decryption fallback
        val fakePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 73, 72, 68, 82)
        val hexKey32 = "00112233445566778899aabbccddeeff"
        val raw16Key = ByteArray(16) { idx -> hexKey32.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }
        val ivPng = SecurityCrypto.randomBytes(16)
        val pngCipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(raw16Key, "AES"), javax.crypto.spec.IvParameterSpec(ivPng))
        }
        val ctPng = pngCipher.doFinal(fakePng)
        assertArrayEquals(fakePng, TuyaAlarmSnapshotProtocol.decryptTuyaEncryptedImage(ivPng + ctPng, hexKey32))
        val explicitIvHex = ivPng.joinToString("") { "%02x".format(it) }
        assertArrayEquals(fakePng, TuyaAlarmSnapshotProtocol.decryptTuyaEncryptedImage(ctPng, hexKey32, explicitIvHex))

        // 10. Multi-entry batched status[]/properties[] preserves alarmPayload + path words never misclassify motion as doorbell!
        val motionWithDoorbellInPath = """{"v":"5.0","cmd":"ipc_motion","type":"image","files":[["ty-eu-storage30","/doorbell-cam/ring/1.jpeg","0123456789abcdef","1796799195"]]}"""
        val motionWithDoorbellB64 = Base64.getEncoder().encodeToString(motionWithDoorbellInPath.toByteArray(Charsets.UTF_8))
        val batchedMotion = """{"status":[],"bizCode":"devicePropertyMessage","bizData":{"devId":"bf0000000000000000test","properties":[{"code":"pir","value":true},{"code":"initiative_message","time":1796712795000,"value":"$motionWithDoorbellB64"}]}}"""
        val parsedBatchedMot = DoorbellCallEngine.parsePulsarBusinessPayload(batchedMotion, targetDeviceId = "bf0000000000000000test", fallbackEventId = "m3")
        assertNotNull(parsedBatchedMot)
        assertEquals("Path containing 'doorbell'/'ring' must NOT misclassify ipc_motion as DOORBELL", PulsarEventKind.MOTION, parsedBatchedMot!!.kind)
        assertNotNull("Batched motion must retain alarmPayload from entry #2", parsedBatchedMot.alarmPayload?.encryptedRef)

        val batchedDoorbell = """{"devId":"bf0000000000000000test","status":[{"code":"doorbell_active","value":true},{"code":"doorbell_pic","t":1796712800000,"value":"$dbV5B64"}]}"""
        val parsedBatchedDb = DoorbellCallEngine.parsePulsarBusinessPayload(batchedDoorbell, targetDeviceId = "bf0000000000000000test", fallbackEventId = "m4")
        assertNotNull(parsedBatchedDb)
        assertEquals(PulsarEventKind.DOORBELL, parsedBatchedDb!!.kind)
        assertNotNull("Batched doorbell must retain alarmPayload from doorbell_pic entry", parsedBatchedDb.alarmPayload?.encryptedRef)

        val alarmMsgB64 = """{"devId":"bf0000000000000000test","status":[{"code":"alarm_message","t":1796712805000,"value":"$dbV5B64"}]}"""
        val parsedAlarmDb = DoorbellCallEngine.parsePulsarBusinessPayload(alarmMsgB64, targetDeviceId = "bf0000000000000000test", fallbackEventId = "m5")
        assertEquals(PulsarEventKind.DOORBELL, parsedAlarmDb?.kind)
    }

    @Test
    fun headlessFrameSelectorPreservesEarliestPersonOrMotionFrameOverLateEmptyDoorway() {
        // Frame 1 (t=+2s): first clear non-blank frame captured right as person opens door
        val t1 = HeadlessFrameSelector.classifyFrame(nonBlank = true, knownFaceCount = 0, unknownFaceDetected = false, motionInRoi = false, vehicleCandidate = false)
        assertEquals(HeadlessFrameTier.FIRST_CLEAR, t1)
        assertTrue(HeadlessFrameSelector.shouldReplace(HeadlessFrameTier.NONE, 0f, t1, 0f))

        // Frame 2 (t=+7s): late static empty closed doorway (no face, no motion) must NEVER overwrite Frame 1!
        val tLateEmpty = HeadlessFrameSelector.classifyFrame(nonBlank = true, knownFaceCount = 0, unknownFaceDetected = false, motionInRoi = false, vehicleCandidate = false)
        assertFalse("Late empty frame must NOT overwrite earliest clear frame", HeadlessFrameSelector.shouldReplace(t1, 0f, tLateEmpty, 0f))

        // Active motion frame DOES upgrade plain FIRST_CLEAR, and subsequent static/motion frames do NOT overwrite the earliest motion frame
        val tMotion = HeadlessFrameSelector.classifyFrame(nonBlank = true, knownFaceCount = 0, unknownFaceDetected = false, motionInRoi = true, vehicleCandidate = false)
        assertEquals(HeadlessFrameTier.ACTIVE_MOTION_OR_VEHICLE, tMotion)
        assertTrue(HeadlessFrameSelector.shouldReplace(t1, 0f, tMotion, 0f))
        assertFalse("Second motion frame must keep earliest motion frame", HeadlessFrameSelector.shouldReplace(tMotion, 0f, tMotion, 0f))
        assertFalse("Late empty frame must NOT overwrite motion frame", HeadlessFrameSelector.shouldReplace(tMotion, 0f, tLateEmpty, 0f))

        // Unknown face upgrades motion (and keeps earliest unknown face); Known face upgrades unknown face; +2f sharpness hysteresis
        val tUnknown = HeadlessFrameSelector.classifyFrame(nonBlank = true, knownFaceCount = 0, unknownFaceDetected = true, motionInRoi = true, vehicleCandidate = false)
        val tKnown = HeadlessFrameSelector.classifyFrame(nonBlank = true, knownFaceCount = 1, unknownFaceDetected = false, motionInRoi = true, vehicleCandidate = false)
        assertTrue(HeadlessFrameSelector.shouldReplace(tMotion, 0f, tUnknown, 0f))
        assertFalse("Second unknown face keeps earliest unknown frame", HeadlessFrameSelector.shouldReplace(tUnknown, 0f, tUnknown, 50f))
        assertTrue(HeadlessFrameSelector.shouldReplace(tUnknown, 0f, tKnown, 24f))
        assertFalse("Sharpness delta <= 2f must NOT churn known frame", HeadlessFrameSelector.shouldReplace(tKnown, 24f, tKnown, 26f))
        assertTrue("Sharpness delta > 2f upgrades known frame", HeadlessFrameSelector.shouldReplace(tKnown, 24f, tKnown, 26.1f))
        assertFalse(HeadlessFrameSelector.shouldReplace(tKnown, 40f, tKnown, 30f))
        assertFalse("Blank black frame must NEVER replace valid frame", HeadlessFrameSelector.shouldReplace(t1, 0f, HeadlessFrameTier.NONE, 0f))
    }
}
