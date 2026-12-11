package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HapticAndNotificationPolicyTest {

    @Test
    fun allIphoneStyleHapticProfilesAreValidAndMutuallyDistinct() {
        val activeProfiles = listOf(
            HapticProfile.MOTION,
            HapticProfile.FACE_KNOWN,
            HapticProfile.FACE_UNKNOWN,
            HapticProfile.CRITICAL_SECURITY,
            HapticProfile.DOORBELL_CALL,
            HapticProfile.ACTIVITY_SUBTLE
        )
        val specs = activeProfiles.map { HapticSignaturePolicy.waveformFor(it) }
        for (spec in specs) {
            assertTrue("Invalid waveform for ${spec.profile}", HapticSignaturePolicy.isValidWaveform(spec))
            if (spec.profile == HapticProfile.DOORBELL_CALL) {
                assertEquals(0, spec.repeatIndex)
            } else {
                assertEquals(-1, spec.repeatIndex)
            }
        }
        // Every alert category MUST feel distinct (no identical timings+amplitudes shared across profiles)
        for (i in specs.indices) {
            for (j in i + 1 until specs.size) {
                assertNotEquals(
                    "Profiles ${specs[i].profile} and ${specs[j].profile} must be distinct",
                    specs[i].timingsMs.toList() to specs[i].amplitudes.toList(),
                    specs[j].timingsMs.toList() to specs[j].amplitudes.toList()
                )
            }
        }
    }

    @Test
    fun eventKindsMapToExpectedDistinctHapticProfiles() {
        assertEquals(HapticProfile.DOORBELL_CALL, HapticSignaturePolicy.profileForEvent("doorbell_ring"))
        assertEquals(HapticProfile.CRITICAL_SECURITY, HapticSignaturePolicy.profileForEvent("suspicious_night", "critical"))
        assertEquals(HapticProfile.CRITICAL_SECURITY, HapticSignaturePolicy.profileForEvent("suspicious_tamper"))
        assertEquals(HapticProfile.FACE_UNKNOWN, HapticSignaturePolicy.profileForEvent("face_unknown"))
        assertEquals(HapticProfile.FACE_UNKNOWN, HapticSignaturePolicy.profileForEvent("person_detected"))
        assertEquals(HapticProfile.FACE_KNOWN, HapticSignaturePolicy.profileForEvent("face_known"))
        assertEquals(HapticProfile.FACE_KNOWN, HapticSignaturePolicy.profileForEvent("test_preview"))
        assertEquals(HapticProfile.MOTION, HapticSignaturePolicy.profileForEvent("motion"))
        assertEquals(HapticProfile.ACTIVITY_SUBTLE, HapticSignaturePolicy.profileForEvent("door_open"))
        assertEquals(HapticProfile.ACTIVITY_SUBTLE, HapticSignaturePolicy.profileForEvent("vehicle"))
        assertEquals(HapticProfile.ACTIVITY_SUBTLE, HapticSignaturePolicy.profileForEvent("night_watch_start"))
        assertEquals(HapticProfile.ACTIVITY_SUBTLE, HapticSignaturePolicy.profileForEvent("scheduled_photo"))
    }

    @Test
    fun hapticGuardRespectsSilentModeDndChannelSettingAndSilentUpdates() {
        // Normal & Vibrate modes allow haptics
        assertTrue(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_NORMAL,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALL,
                channelAllowsVibration = true,
                isCriticalOrCall = false
            )
        )
        assertTrue(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_VIBRATE,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALL,
                channelAllowsVibration = true,
                isCriticalOrCall = false
            )
        )
        // Silent ringer mode suppresses haptics
        assertFalse(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_SILENT,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALL,
                channelAllowsVibration = true,
                isCriticalOrCall = true
            )
        )
        // Total silence DND suppresses haptics
        assertFalse(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_NORMAL,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_NONE,
                channelAllowsVibration = true,
                isCriticalOrCall = true
            )
        )
        // Alarms-only DND suppresses non-critical motion but permits critical/doorbell
        assertFalse(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_NORMAL,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALARMS,
                channelAllowsVibration = true,
                isCriticalOrCall = false
            )
        )
        assertTrue(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_NORMAL,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALARMS,
                channelAllowsVibration = true,
                isCriticalOrCall = true
            )
        )
        // Disabled user toggle, silent updates, or OS channel mute all suppress haptics
        assertFalse(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = false,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_NORMAL,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALL,
                channelAllowsVibration = true,
                isCriticalOrCall = true
            )
        )
        assertFalse(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = true,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_NORMAL,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALL,
                channelAllowsVibration = true,
                isCriticalOrCall = true
            )
        )
        assertFalse(
            HapticSignaturePolicy.shouldVibrate(
                hapticsEnabled = true,
                silentUpdate = false,
                ringerMode = HapticSignaturePolicy.RINGER_MODE_NORMAL,
                interruptionFilter = HapticSignaturePolicy.INTERRUPTION_FILTER_ALL,
                channelAllowsVibration = false,
                isCriticalOrCall = true
            )
        )
    }

    @Test
    fun transientServiceBannerAutoHidesWhilePhotoMotionAndSecurityAlertsPersistInShade() {
        assertTrue(HapticSignaturePolicy.shouldAutoHideServiceBanner(isForegroundServiceBanner = true))
        assertFalse(HapticSignaturePolicy.shouldAutoHideServiceBanner(isForegroundServiceBanner = false))
        assertTrue(HapticSignaturePolicy.SERVICE_BANNER_AUTO_HIDE_MS in 3_000L..8_000L)

        // Motion with photo & security alerts MUST NEVER auto-expire from the shade
        assertFalse(HapticSignaturePolicy.shouldAlertNotificationAutoExpire("motion", hasPhoto = true))
        assertFalse(HapticSignaturePolicy.shouldAlertNotificationAutoExpire("face_known", hasPhoto = true))
        assertFalse(HapticSignaturePolicy.shouldAlertNotificationAutoExpire("face_unknown", hasPhoto = true))
        assertFalse(HapticSignaturePolicy.shouldAlertNotificationAutoExpire("suspicious_night", hasPhoto = true))

        // Night intrusion notifications MUST allow dark Night-IR evidence photos
        val nightSpec = NotificationCatalog.buildSpec(NotificationEventPayload(kind = "suspicious_night"))
        assertTrue(nightSpec.allowDarkEvidencePhoto)
    }
}
