package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class CameraNodeEngineTest {

    @Test
    fun testSdcSigEncryptDecryptRoundtrip() {
        val key = FcmPrivacyEngine.generateFamilySecretKey()
        val wrongKey = FcmPrivacyEngine.generateFamilySecretKey()
        val payload = """{"type":"offer","sdp":"v=0\r\no=- 123 2 IN IP4 127.0.0.1\r\n"}"""

        val wire = CameraNodeCrypto.encryptJson(payload, key)
        assertNotNull(wire)
        assertTrue(wire!!.startsWith(CameraNodeCrypto.WIRE_PREFIX))

        val decrypted = CameraNodeCrypto.decryptJson(wire, key)
        assertEquals(payload, decrypted)

        // Wrong key must fail GCM tag verification
        assertNull(CameraNodeCrypto.decryptJson(wire, wrongKey))

        // Tampered ciphertext must fail
        val tampered = wire.dropLast(2) + if (wire.endsWith("AA")) "BB" else "AA"
        assertNull(CameraNodeCrypto.decryptJson(tampered, key))
    }

    @Test
    fun testMotionDetectorRejectsLightJumpAndDetectsIntenseMotion() {
        val det = CameraNodeMotionDetector()
        val base = ByteArray(1000) { 60.toByte() }
        det.analyzeFrame(base, CameraNodeSensitivity.MEDIUM)

        // Whole-frame light switch jump (+60 on every pixel) must be rejected
        val lightJump = ByteArray(1000) { 120.toByte() }
        val jumpRes = det.analyzeFrame(lightJump, CameraNodeSensitivity.MEDIUM)
        assertFalse(jumpRes.motionDetected)
        assertFalse(jumpRes.intenseSustainedMotion)

        // Reset baseline and feed 4 consecutive intense localized bursts (15% of frame changing strongly)
        det.analyzeFrame(base, CameraNodeSensitivity.MEDIUM)
        var lastRes = det.analyzeFrame(base, CameraNodeSensitivity.MEDIUM)
        for (step in 1..4) {
            val frame = base.copyOf()
            val v = if (step % 2 == 1) 180.toByte() else 20.toByte()
            for (i in 0 until 150) frame[i] = v
            lastRes = det.analyzeFrame(frame, CameraNodeSensitivity.MEDIUM)
        }
        assertTrue(lastRes.motionDetected)
        assertTrue(lastRes.intenseSustainedMotion)
    }

    @Test
    fun testAudioDetectorIgnoresQuietHumAndCatchesVocalBurst() {
        val det = CameraNodeAudioDetector()
        val quiet = ShortArray(4000) { i -> (sin(i * 0.05) * 450).toInt().toShort() }
        repeat(4) {
            val r = det.analyzePcm16(quiet, quiet.size, CameraNodeSensitivity.MEDIUM)
            assertFalse(r.loudSoundDetected)
        }

        // Loud sharp vocal-band burst (~1.6 kHz @ 16kHz -> ZCR ~0.20, high amplitude)
        val loud = ShortArray(4000) { i -> (sin(2.0 * PI * 1600.0 * i / 16000.0) * 18000).toInt().toShort() }
        det.analyzePcm16(loud, loud.size, CameraNodeSensitivity.MEDIUM)
        val confirmed = det.analyzePcm16(loud, loud.size, CameraNodeSensitivity.MEDIUM)
        assertTrue(confirmed.loudSoundDetected)
        assertTrue(confirmed.sharpVocalBurst)
    }

    @Test
    fun testAlertPolicyFusesMotionAndSoundWithCooldowns() {
        val policy = CameraNodeAlertPolicy(normalCooldownMs = 25_000L, criticalCooldownMs = 12_000L, fusionWindowMs = 6_000L)
        val motionRes = MotionAnalysisResult(true, false, 0.05f, 1f, 0)
        val soundRes = AudioAnalysisResult(true, true, 0.35f, 0.6f, 0.02f, 0.18f)

        val first = policy.evaluate(1_000L, true, true, motionRes, null)
        assertEquals(CameraNodeAlertKind.MOTION, first)

        // Sound arriving 2 seconds later escalates immediately to COMBINED_URGENT
        val second = policy.evaluate(3_000L, true, true, null, soundRes)
        assertEquals(CameraNodeAlertKind.COMBINED_URGENT, second)

        // Immediate repeat within 12s critical cooldown is suppressed
        val third = policy.evaluate(6_000L, true, true, null, soundRes)
        assertNull(third)

        // After critical cooldown expires, next urgent alert passes
        val fourth = policy.evaluate(16_000L, true, true, null, soundRes)
        assertEquals(CameraNodeAlertKind.LOUD_SOUND, fourth)
    }

    @Test
    fun testCameraNodeRoleCapabilitiesAndWakeKinds() {
        assertEquals(DeviceRole.CAMERA_NODE, DeviceRole.fromWire("camera_node"))
        val caps = MultiDeviceRolePolicy.capabilitiesFor(DeviceRole.CAMERA_NODE, "direct_cloud", fcmEnabled = true)
        assertFalse(caps.allowTuyaPulsar)
        assertFalse(caps.allowBackgroundHeadlessBurst)
        assertTrue(caps.allowFcmWake)

        assertEquals(FcmWakeEventKind.CAM_STREAM, FcmWakeEventKind.fromWire("cam_stream"))
        assertEquals(FcmWakeEventKind.CAM_ALERT, FcmWakeEventKind.fromWire("cam_alert"))
    }

    @Test
    fun testDefaultAlertPolicyUsesSpamSafeCooldownsAndRoomNotificationsKeepTitle() {
        val policy = CameraNodeAlertPolicy()
        val motionRes = MotionAnalysisResult(true, false, 0.08f, 1f, 0)
        val soundRes = AudioAnalysisResult(true, true, 0.35f, 0.6f, 0.02f, 0.18f)

        assertEquals(CameraNodeAlertKind.MOTION, policy.evaluate(1_000L, true, true, motionRes, null))
        assertNull("Normal motion within 60s default cooldown must be suppressed", policy.evaluate(40_000L, true, true, motionRes, null))
        assertEquals(CameraNodeAlertKind.MOTION, policy.evaluate(62_000L, true, true, motionRes, null))

        // Sound escalates immediately from normal motion, then respects 30s default critical cooldown
        assertEquals(CameraNodeAlertKind.COMBINED_URGENT, policy.evaluate(63_000L, true, true, null, soundRes))
        assertNull("Critical alert within 30s default cooldown must be suppressed", policy.evaluate(85_000L, true, true, null, soundRes))
        assertEquals(CameraNodeAlertKind.LOUD_SOUND, policy.evaluate(94_000L, true, true, null, soundRes))

        // Room camera notifications MUST preserve room title & never display door-camera text or allow door open
        for (kind in listOf("room_motion", "room_sound", "room_intense_motion", "room_urgent")) {
            val spec = NotificationCatalog.buildSpec(
                NotificationEventPayload(
                    kind = kind,
                    severity = if (kind == "room_motion") "warning" else "critical",
                    title = "تنبيه — غرفة النوم",
                    details = "رصد نشاط داخل الغرفة"
                )
            )
            assertEquals("كاميرا الغرفة", spec.subText)
            assertEquals("تنبيه — غرفة النوم", spec.title)
            assertFalse(spec.title.contains("الباب"))
            assertFalse(spec.allowDoorOpenAction)
            assertTrue(spec.allowDarkEvidencePhoto)
        }
    }
}
