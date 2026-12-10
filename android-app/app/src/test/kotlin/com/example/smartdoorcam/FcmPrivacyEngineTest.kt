package com.example.smartdoorcam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FcmPrivacyEngineTest {

    @Test
    fun encryptAndDecryptWakePayload_roundTripsAndMatchesFixedCrossPlatformVector() {
        // Fixed 32-byte key & 12-byte IV shared with rust-app/src/fcm.rs cross-platform test vector!
        val fixedKey = ByteArray(32) { i -> (i + 1).toByte() }
        val fixedIv = ByteArray(12) { i -> (0xA0 + i).toByte() }
        val ts = 1_765_324_800_000L
        val payload = FcmWakePayload(
            version = 1,
            eventKind = FcmWakeEventKind.RING,
            timestampMs = ts,
            eventId = "evt_cross_001",
            source = "relay"
        )

        val canonical = FcmPrivacyEngine.serializeCanonicalWakeJson(payload)
        assertEquals(
            """{"v":1,"ev":"ring","ts":1765324800000,"id":"evt_cross_001","src":"relay"}""",
            canonical
        )

        val wire = FcmPrivacyEngine.encryptWakePayloadWithIv(payload, fixedKey, fixedIv)
        assertTrue(wire.startsWith("SDCM1:"))
        assertTrue(wire.length < FcmPrivacyEngine.MAX_WIRE_BYTES)
        // Ciphertext must NEVER contain plaintext keywords or eventId
        assertFalse(wire.contains("ring"))
        assertFalse(wire.contains("evt_cross_001"))

        // Known AES-256-GCM cross-platform vector pinned identically across OpenSSL, Kotlin javax.crypto, and Rust ring!
        val expectedCrossPlatformWire =
            "SDCM1:oKGio6SlpqeoqaqrwvNLRMeEdiYaeIBR0/dJ6jD1nDssG0K+FmzjyGF87A0B4an43/6SXUlU+rvDQDp4esQft7/EzuV5xq/SsURkSpZg0YHCSjXTp1C+Zmv95t7r6PiR8MXUkj4="
        assertEquals(expectedCrossPlatformWire, wire)

        val dec = FcmPrivacyEngine.decryptAndValidateWake(expectedCrossPlatformWire, fixedKey, nowMs = ts + 1_500L)
        assertTrue("Expected Accepted, got $dec", dec is FcmWakeValidationResult.Accepted)
        val acc = (dec as FcmWakeValidationResult.Accepted).payload
        assertEquals(payload, acc)

        // Random-IV encryption round-trips cleanly for every allowed event kind
        val randomKey = FcmPrivacyEngine.generateFamilySecretKey()
        for (kind in FcmWakeEventKind.entries) {
            val p = FcmWakePayload(1, kind, ts, "evt_${kind.wireValue}", "home_server")
            val enc = FcmPrivacyEngine.encryptWakePayload(p, randomKey)
            val res = FcmPrivacyEngine.decryptAndValidateWake(enc, randomKey, nowMs = ts + 500L)
            assertEquals(FcmWakeValidationResult.Accepted(p), res)
        }
    }

    @Test
    fun decryptWakePayload_rejectsWrongKeyTamperedBytesAndBadPrefix() {
        val key1 = ByteArray(32) { 0x11 }
        val key2 = ByteArray(32) { 0x22 }
        val ts = 1_765_324_800_000L
        val payload = FcmWakePayload(1, FcmWakeEventKind.MOTION, ts, "evt_tamper_1", "relay")
        val wire = FcmPrivacyEngine.encryptWakePayload(payload, key1)

        // Wrong family key must fail GCM auth cleanly
        val wrongKeyRes = FcmPrivacyEngine.decryptAndValidateWake(wire, key2, nowMs = ts + 100L)
        assertEquals(
            FcmRejectReason.DECRYPT_FAILED,
            (wrongKeyRes as FcmWakeValidationResult.Rejected).reason
        )

        // Tampered ciphertext byte must fail GCM auth
        val chars = wire.toCharArray()
        val flipIdx = chars.lastIndex - 3
        chars[flipIdx] = if (chars[flipIdx] == 'A') 'B' else 'A'
        val tamperedRes = FcmPrivacyEngine.decryptAndValidateWake(String(chars), key1, nowMs = ts + 100L)
        assertEquals(
            FcmRejectReason.DECRYPT_FAILED,
            (tamperedRes as FcmWakeValidationResult.Rejected).reason
        )

        // Missing or wrong prefix rejected
        val badPrefix = FcmPrivacyEngine.decryptAndValidateWake("PLAIN:abc", key1, nowMs = ts)
        assertEquals(
            FcmRejectReason.EMPTY_OR_BAD_PREFIX,
            (badPrefix as FcmWakeValidationResult.Rejected).reason
        )

        // Oversized payload (> 2 KB) rejected immediately
        val huge = "SDCM1:" + "A".repeat(2100)
        val hugeRes = FcmPrivacyEngine.decryptAndValidateWake(huge, key1, nowMs = ts)
        assertEquals(
            FcmRejectReason.EXCEEDS_MAX_SIZE,
            (hugeRes as FcmWakeValidationResult.Rejected).reason
        )
    }

    @Test
    fun privacyGate_strictlyBlocksAnyPiiNamesPhotosUrlsOrUnknownFields() {
        val ts = 1_765_324_800_000L
        val piiSamples = listOf(
            """{"v":1,"ev":"ring","ts":$ts,"id":"e1","src":"relay","name":"أحمد"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e2","src":"relay","person":"سعيد"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e3","src":"relay","face":"f_123"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e4","src":"relay","image":"base64data"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e5","src":"relay","photo":"/media/snapshots/a.jpg"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e6","src":"relay","snapshot":"https://example.com/a.jpg"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e7","src":"relay","url":"https://192.168.1.5/live.jpg"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e8","src":"relay","role":"عائلة"}""",
            """{"v":1,"ev":"ring","ts":$ts,"id":"e9","src":"relay","extra_unknown":"x"}"""
        )
        for (sample in piiSamples) {
            val res = FcmPrivacyEngine.sanitizeAndValidateWakePayload(sample, nowMs = ts + 1000L)
            assertTrue("Expected PII rejection for $sample, got $res", res is FcmWakeValidationResult.Rejected)
            assertEquals(
                "Expected FORBIDDEN_PII_FIELD for $sample",
                FcmRejectReason.FORBIDDEN_PII_FIELD,
                (res as FcmWakeValidationResult.Rejected).reason
            )
        }

        // URL smuggled inside an allowed field (`id`) must also be blocked
        val smuggledUrl = """{"v":1,"ev":"ring","ts":$ts,"id":"https://evil.test/x.jpg","src":"relay"}"""
        val urlRes = FcmPrivacyEngine.sanitizeAndValidateWakePayload(smuggledUrl, nowMs = ts + 1000L)
        assertEquals(
            FcmRejectReason.FORBIDDEN_CONTENT,
            (urlRes as FcmWakeValidationResult.Rejected).reason
        )

        // Case-variant duplicate key smuggling (`"V":"Ahmed Ali"` alongside `"v":1`) MUST be rejected!
        val caseSmuggle = """{"v":1,"V":"Ahmed Ali","ev":"ring","ts":$ts,"id":"e10","src":"relay"}"""
        val smuggleRes = FcmPrivacyEngine.sanitizeAndValidateWakePayload(caseSmuggle, nowMs = ts + 1000L)
        assertEquals(
            FcmRejectReason.FORBIDDEN_PII_FIELD,
            (smuggleRes as FcmWakeValidationResult.Rejected).reason
        )
    }

    @Test
    fun antiReplayAndDedup_rejectsStaleFutureAndDuplicateWakeEvents() {
        val ts = 1_765_324_800_000L
        val validJson = """{"v":1,"ev":"ring","ts":$ts,"id":"evt_dup_99","src":"relay"}"""

        // Fresh (10s old) -> accepted
        assertTrue(
            FcmPrivacyEngine.sanitizeAndValidateWakePayload(validJson, nowMs = ts + 10_000L)
                is FcmWakeValidationResult.Accepted
        )
        // Stale (> 90s old) -> rejected as REPLAY_EXPIRED
        val stale = FcmPrivacyEngine.sanitizeAndValidateWakePayload(validJson, nowMs = ts + 95_000L)
        assertEquals(
            FcmRejectReason.REPLAY_EXPIRED,
            (stale as FcmWakeValidationResult.Rejected).reason
        )
        // Future (> 30s ahead) -> rejected as FUTURE_TIMESTAMP_SKEW
        val future = FcmPrivacyEngine.sanitizeAndValidateWakePayload(validJson, nowMs = ts - 45_000L)
        assertEquals(
            FcmRejectReason.FUTURE_TIMESTAMP_SKEW,
            (future as FcmWakeValidationResult.Rejected).reason
        )

        // Cross-channel deduplicator (FCM + Pulsar + Shadow Poll)
        val dedup = FcmWakeDeduplicator(maxEntries = 16, ttlMs = 120_000L)
        assertTrue(dedup.checkAndRecord("evt_dup_99", nowMs = ts))
        assertFalse(dedup.checkAndRecord("evt_dup_99", nowMs = ts + 5_000L))
        assertTrue(dedup.checkAndRecord("evt_other_100", nowMs = ts + 5_000L))
        // After TTL expiry, same ID may be accepted again
        assertTrue(dedup.checkAndRecord("evt_dup_99", nowMs = ts + 125_000L))
    }

    @Test
    fun multiDeviceRolePolicy_preventsPulsarStealingAndCameraCollisionsAcrossFourPhones() {
        // 1. PRIMARY phone owns Tuya Pulsar + background AI bursts + doorbell bursts
        val primary = MultiDeviceRolePolicy.capabilitiesFor(DeviceRole.PRIMARY, "direct_cloud", fcmEnabled = true)
        assertTrue(primary.allowTuyaPulsar)
        assertTrue(primary.allowBackgroundHeadlessBurst)
        assertTrue(primary.allowDoorbellBackgroundBurst)
        assertTrue(primary.allowFcmWake)
        assertTrue(primary.allowManualLiveAndDoor)

        // 2. FAMILY_MEMBER phones NEVER steal Pulsar Failover or fire competing camera bursts!
        val family = MultiDeviceRolePolicy.capabilitiesFor(DeviceRole.FAMILY_MEMBER, "direct_cloud", fcmEnabled = true)
        assertFalse(family.allowTuyaPulsar)
        assertFalse(family.allowBackgroundHeadlessBurst)
        assertFalse(family.allowDoorbellBackgroundBurst)
        assertFalse(family.allowFallbackCloudPoll)
        assertTrue(family.allowFcmWake)
        assertTrue(family.allowManualLiveAndDoor)

        // 3. HOME_SERVER_CLIENT disables Pulsar/direct bursts and fetches visitor snapshot from rust-app
        val serverClient = MultiDeviceRolePolicy.capabilitiesFor(DeviceRole.HOME_SERVER_CLIENT, "pc_server", fcmEnabled = true)
        assertFalse(serverClient.allowTuyaPulsar)
        assertFalse(serverClient.allowBackgroundHeadlessBurst)
        assertFalse(serverClient.allowDoorbellBackgroundBurst)
        assertTrue(serverClient.allowLanSse)
        assertTrue(serverClient.fetchVisitorFromHomeServer)
        assertTrue(serverClient.allowFcmWake)
        assertTrue(serverClient.allowManualLiveAndDoor)

        // Wire parsing defaults safely to PRIMARY
        assertEquals(DeviceRole.PRIMARY, DeviceRole.fromWire(null))
        assertEquals(DeviceRole.FAMILY_MEMBER, DeviceRole.fromWire("family_member"))
        assertEquals(DeviceRole.HOME_SERVER_CLIENT, DeviceRole.fromWire("home_server_client"))
    }

    @Test
    fun familyKeyPinBundle_exportsAndImportsWithArabicDigitsAndLineWraps() {
        val secretKey = FcmPrivacyEngine.generateFamilySecretKey()
        val bundle = FcmPrivacyEngine.exportFamilyKeyPinBundle(
            secretKey32 = secretKey,
            pin = "482910",
            relayUrl = "https://smartdoorcam-fcm-relay.example.workers.dev",
            relayToken = "cf_relay_secret_token_0123456789abcdef"
        )
        assertTrue(bundle.startsWith("SDCK1:"))

        // Simulate WhatsApp line-wrap + surrounding Arabic text + Arabic-Indic PIN digits (`٤٨٢٩١٠`)
        val wrapped = "مفتاح العائلة:\n${bundle.substring(0, 24)}\n  ${bundle.substring(24)} \u200F"
        val decoded = FcmPrivacyEngine.importFamilyKeyPinBundle(wrapped, pin = "٤٨٢٩١٠")
        assertNotNull(decoded)
        assertArrayEquals(secretKey, decoded!!.keyBytes)
        assertEquals("https://smartdoorcam-fcm-relay.example.workers.dev", decoded.relayUrl)
        assertEquals("cf_relay_secret_token_0123456789abcdef", decoded.relayToken)
        decoded.wipe()

        // Wrong PIN must fail cleanly
        assertNull(FcmPrivacyEngine.importFamilyKeyPinBundle(bundle, pin = "000000"))

        // Legacy bundle without optional `"t"` relayToken must remain 100% backwards-compatible
        val legacyBundle = FcmPrivacyEngine.exportFamilyKeyPinBundle(
            secretKey32 = secretKey,
            pin = "482910",
            relayUrl = "https://192.168.1.50:8787"
        )
        val decodedLegacy = FcmPrivacyEngine.importFamilyKeyPinBundle(legacyBundle, pin = "482910")
        assertNotNull(decodedLegacy)
        assertArrayEquals(secretKey, decodedLegacy!!.keyBytes)
        assertEquals("https://192.168.1.50:8787", decodedLegacy.relayUrl)
        assertEquals("", decodedLegacy.relayToken)
        decodedLegacy.wipe()

        // Token masking never exposes raw token
        assertEquals("eK9x...8a2Q", FcmPrivacyEngine.maskTokenForUi("eK9xABCDEF12345678908a2Q"))
        assertEquals("", FcmPrivacyEngine.maskTokenForUi("   "))
        assertEquals(8, FcmPrivacyEngine.keyFingerprintShort(secretKey).length)
    }

    @Test
    fun effectiveFcmRelayUrl_ignoresLoopbackAndFallsBackToLanServer() {
        assertTrue(ServerConfig.isLoopbackUrl("http://127.0.0.1:8787"))
        assertTrue(ServerConfig.isLoopbackUrl("https://localhost:8787"))
        assertFalse(ServerConfig.isLoopbackUrl("https://192.168.100.2:8787"))

        val poisoned = ServerConfig(
            serverUrl = "https://192.168.100.2:8787/",
            apiToken = "tok",
            safeHoldToOpen = true,
            alertsEnabled = true,
            fcmRelayUrl = "http://127.0.0.1:8787"
        )
        assertEquals("https://192.168.100.2:8787", poisoned.effectiveFcmRelayUrl())

        val validRelay = ServerConfig(
            serverUrl = "https://192.168.100.2:8787",
            apiToken = "home_pc_secret_token",
            safeHoldToOpen = true,
            alertsEnabled = true,
            fcmRelayUrl = "https://relay.example.com/"
        )
        assertEquals("https://relay.example.com", validRelay.effectiveFcmRelayUrl())
        assertTrue(validRelay.usesDedicatedFcmRelay())
        // Dedicated Cloudflare relay MUST NOT fall back to Home PC apiToken!
        assertEquals("https://relay.example.com" to "", DoorApiClient.resolveRelayTarget(validRelay, ""))
        assertEquals("https://relay.example.com" to "cf_secret", DoorApiClient.resolveRelayTarget(validRelay, "cf_secret"))
        // Home PC server fallback MUST NOT send Cloudflare relay token to Home PC!
        assertFalse(poisoned.usesDedicatedFcmRelay())
        assertEquals("https://192.168.100.2:8787" to "tok", DoorApiClient.resolveRelayTarget(poisoned, "cf_secret"))
    }
}
