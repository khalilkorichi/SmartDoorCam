package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class TuyaQuotaEconomyAndMissedRingTest {

    @Test
    fun classifyApiPathCategorizesEveryTuyaEndpointAccurately() {
        assertEquals(TuyaApiCategory.TOKEN, TuyaQuotaEconomyPolicy.classifyApiPath("/v1.0/token?grant_type=1"))
        assertEquals(TuyaApiCategory.WEBRTC, TuyaQuotaEconomyPolicy.classifyApiPath("/v1.0/devices/dev1/webrtc-configs"))
        assertEquals(TuyaApiCategory.WEBRTC, TuyaQuotaEconomyPolicy.classifyApiPath("/v1.0/open-hub/access/config"))
        assertEquals(TuyaApiCategory.DOOR, TuyaQuotaEconomyPolicy.classifyApiPath("/v2.0/cloud/thing/dev1/shadow/properties/issue"))
        assertEquals(TuyaApiCategory.DOOR, TuyaQuotaEconomyPolicy.classifyApiPath("/v2.0/cloud/scene/rule/rule1/actions/trigger"))
        assertEquals(TuyaApiCategory.SNAPSHOT, TuyaQuotaEconomyPolicy.classifyApiPath("/v1.0/devices/dev1/movement-configs"))
        assertEquals(TuyaApiCategory.LOGS, TuyaQuotaEconomyPolicy.classifyApiPath("/v2.0/cloud/thing/dev1/report-logs?codes=doorbell_pic"))
        assertEquals(TuyaApiCategory.SHADOW_POLL, TuyaQuotaEconomyPolicy.classifyApiPath("/v2.0/cloud/thing/dev1/shadow/properties?codes=doorbell_pic"))
        assertEquals(TuyaApiCategory.HEALTH, TuyaQuotaEconomyPolicy.classifyApiPath("/v1.0/devices/dev1"))
        assertEquals(TuyaApiCategory.HEALTH, TuyaQuotaEconomyPolicy.classifyApiPath("/v2.0/cloud/thing/dev1/shadow/properties"))
    }

    @Test
    fun evaluateTierTransitionsSmoothlyFromNormalToSaverToStrictReserve() {
        assertEquals(QuotaEconomyTier.NORMAL, TuyaQuotaEconomyPolicy.evaluateTier(todayCount = 120, monthCount = 2_400))
        assertEquals(QuotaEconomyTier.SAVER, TuyaQuotaEconomyPolicy.evaluateTier(todayCount = 450, monthCount = 5_000))
        assertEquals(QuotaEconomyTier.SAVER, TuyaQuotaEconomyPolicy.evaluateTier(todayCount = 10, monthCount = 14_000))
        assertEquals(QuotaEconomyTier.STRICT_RESERVE, TuyaQuotaEconomyPolicy.evaluateTier(todayCount = 650, monthCount = 6_000))
        assertEquals(QuotaEconomyTier.STRICT_RESERVE, TuyaQuotaEconomyPolicy.evaluateTier(todayCount = 5, monthCount = 19_500))
    }

    @Test
    fun shouldAllowApiCallAlwaysProtectsDoorLiveDoorbellAndManualActions() {
        for (tier in QuotaEconomyTier.entries) {
            assertTrue(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.TOKEN, tier))
            assertTrue(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.DOOR, tier))
            assertTrue(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.WEBRTC, tier))
            assertTrue(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.SNAPSHOT, tier, isDoorbellPriority = true))
            assertTrue(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.HEALTH, tier, isUserInitiated = true))
        }
        // Background non-essential calls throttle under SAVER and STRICT_RESERVE
        assertTrue(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.HEALTH, QuotaEconomyTier.NORMAL))
        assertFalse(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.HEALTH, QuotaEconomyTier.SAVER))
        assertFalse(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.SHADOW_POLL, QuotaEconomyTier.SAVER))
        assertTrue(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.SNAPSHOT, QuotaEconomyTier.SAVER))
        assertFalse(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.SNAPSHOT, QuotaEconomyTier.STRICT_RESERVE))
        assertFalse(TuyaQuotaEconomyPolicy.shouldAllowApiCall(TuyaApiCategory.LOGS, QuotaEconomyTier.STRICT_RESERVE))
    }

    @Test
    fun effectiveMotionSnapshotCooldownEscalatesByTier() {
        assertEquals(30_000L, TuyaQuotaEconomyPolicy.effectiveMotionSnapshotCooldownMs(QuotaEconomyTier.NORMAL))
        assertEquals(90_000L, TuyaQuotaEconomyPolicy.effectiveMotionSnapshotCooldownMs(QuotaEconomyTier.SAVER))
        assertEquals(Long.MAX_VALUE, TuyaQuotaEconomyPolicy.effectiveMotionSnapshotCooldownMs(QuotaEconomyTier.STRICT_RESERVE))
    }

    @Test
    fun reconnectOnlyCloudBackfillSkipsWhenPulsarConnectedAndRunsAfterOfflineGap() {
        val now = 1_800_000_000_000L
        // Connected Pulsar with no offline gap -> 0 wasted hourly calls
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 0L,
                pulsarConnected = true,
                nowMs = now,
                lastBackfillMs = 0L,
                tier = QuotaEconomyTier.NORMAL
            )
        )
        // Brief <45s network blip -> skip
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 20_000L,
                pulsarConnected = true,
                nowMs = now,
                lastBackfillMs = 0L,
                tier = QuotaEconomyTier.NORMAL
            )
        )
        // Genuine >=45s offline reconnect -> run 1 catch-up call immediately
        assertTrue(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 60_000L,
                pulsarConnected = true,
                nowMs = now,
                lastBackfillMs = 0L,
                tier = QuotaEconomyTier.NORMAL
            )
        )
        // Debounced within 60s of previous backfill
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 120_000L,
                pulsarConnected = true,
                nowMs = now,
                lastBackfillMs = now - 30_000L,
                tier = QuotaEconomyTier.NORMAL
            )
        )
        // STRICT_RESERVE requires >= 5m offline before backfill
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 120_000L,
                pulsarConnected = true,
                nowMs = now,
                lastBackfillMs = 0L,
                tier = QuotaEconomyTier.STRICT_RESERVE
            )
        )
        assertTrue(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 6L * 60_000L,
                pulsarConnected = true,
                nowMs = now,
                lastBackfillMs = 0L,
                tier = QuotaEconomyTier.STRICT_RESERVE
            )
        )
        // Disconnected Pulsar fallback runs only once every 3 hours
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 0L,
                pulsarConnected = false,
                nowMs = now,
                lastBackfillMs = now - 2L * 3_600_000L,
                tier = QuotaEconomyTier.NORMAL
            )
        )
        assertTrue(
            TuyaQuotaEconomyPolicy.shouldRunAutoCloudBackfill(
                offlineDurationMs = 0L,
                pulsarConnected = false,
                nowMs = now,
                lastBackfillMs = now - 3L * 3_600_000L - 1_000L,
                tier = QuotaEconomyTier.NORMAL
            )
        )
    }

    @Test
    fun familyPhonesPreferFreeRelayPhotoFirstOnlyForPrimaryRelayedWakes() {
        assertTrue(
            TuyaQuotaEconomyPolicy.shouldPreferFreeRelayPhotoFirst(
                role = DeviceRole.FAMILY_MEMBER,
                fcmEnabled = true,
                hasRelayUrl = true,
                eventId = "pulsar_1735732800"
            )
        )
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldPreferFreeRelayPhotoFirst(
                role = DeviceRole.FAMILY_MEMBER,
                fcmEnabled = true,
                hasRelayUrl = true,
                eventId = "cf_1735732800"
            )
        )
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldPreferFreeRelayPhotoFirst(
                role = DeviceRole.PRIMARY,
                fcmEnabled = true,
                hasRelayUrl = true,
                eventId = "pulsar_1735732800"
            )
        )
        assertFalse(
            TuyaQuotaEconomyPolicy.shouldPreferFreeRelayPhotoFirst(
                role = DeviceRole.FAMILY_MEMBER,
                fcmEnabled = false,
                hasRelayUrl = true,
                eventId = "pulsar_1735732800"
            )
        )
    }

    @Test
    fun doorbellFreshnessSeparatesLiveRingsFromOfflineStaleRings() {
        val now = 1_800_000_000_000L
        assertEquals(
            DoorbellFreshness.LIVE_NOW,
            DoorbellCallEngine.classifyDoorbellFreshness(now - 5_000L, now, DoorbellTriggerSource.PULSAR_INSTANT)
        )
        assertEquals(
            DoorbellFreshness.LIVE_NOW,
            DoorbellCallEngine.classifyDoorbellFreshness(now - 45_000L, now, DoorbellTriggerSource.FCM_WAKE)
        )
        assertEquals(
            DoorbellFreshness.STALE_MISSED,
            DoorbellCallEngine.classifyDoorbellFreshness(now - 45_001L, now, DoorbellTriggerSource.PULSAR_INSTANT)
        )
        assertEquals(
            DoorbellFreshness.STALE_MISSED,
            DoorbellCallEngine.classifyDoorbellFreshness(now - 10L * 60_000L, now, DoorbellTriggerSource.CLOUD_POLL)
        )
        // Simulated preview always rings live
        assertEquals(
            DoorbellFreshness.LIVE_NOW,
            DoorbellCallEngine.classifyDoorbellFreshness(now - 3_600_000L, now, DoorbellTriggerSource.SIMULATED_TEST)
        )
    }

    @Test
    fun extractMissedRingOriginalTimestampParsesWorkerAndPrimaryIds() {
        val origMs = 1_798_765_432_000L
        assertEquals(
            origMs,
            DoorbellCallEngine.extractMissedRingOriginalTimestampMs("cf_mr_$origMs", fallbackTsMs = 1_798_769_999_000L)
        )
        assertEquals(
            origMs,
            DoorbellCallEngine.extractMissedRingOriginalTimestampMs("mr_$origMs", fallbackTsMs = 1_798_769_999_000L)
        )
        assertEquals(
            1_798_769_999_000L,
            DoorbellCallEngine.extractMissedRingOriginalTimestampMs("evt_unknown", fallbackTsMs = 1_798_769_999L)
        )
    }

    @Test
    fun endByDoorOpenedImmediatelyEndsActiveCallWithSpecificOrWildcardId() {
        val ringing = DoorbellCallEngine.startRinging(
            callId = "ring_42",
            startedAtMs = 10_000L,
            source = DoorbellTriggerSource.PULSAR_INSTANT
        )
        // Mismatched specific callId does not end
        assertEquals(ringing, DoorbellCallEngine.endByDoorOpened(ringing, callId = "other", nowMs = 12_000L))
        // Wildcard blank callId immediately ends active ringing call
        val ended = DoorbellCallEngine.endByDoorOpened(ringing, callId = "", nowMs = 12_500L)
        assertTrue(ended is DoorbellCallState.Ended)
        assertEquals("ring_42", (ended as DoorbellCallState.Ended).callId)
        assertEquals("door_opened", ended.reason)
        // Idempotent on non-ringing states
        assertEquals(ended, DoorbellCallEngine.endByDoorOpened(ended, callId = "", nowMs = 13_000L))
    }

    @Test
    fun fcmPrivacyEngineRoundTripsMissedRingZeroKnowledgeWakeEnvelope() {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val nowMs = 1_798_765_500_000L
        val payload = FcmWakePayload(
            version = 1,
            eventKind = FcmWakeEventKind.MISSED_RING,
            timestampMs = nowMs,
            eventId = "cf_mr_1798765432000",
            source = "relay"
        )
        val encoded = FcmPrivacyEngine.encryptWakePayload(payload, key)
        assertNotNull(encoded)
        val decoded = FcmPrivacyEngine.decryptAndValidateWake(
            wirePayload = encoded,
            secretKey32 = key,
            nowMs = nowMs + 5_000L
        )
        assertTrue(decoded is FcmWakeValidationResult.Accepted)
        val wake = (decoded as FcmWakeValidationResult.Accepted).payload
        assertEquals(FcmWakeEventKind.MISSED_RING, wake.eventKind)
        assertEquals("cf_mr_1798765432000", wake.eventId)
    }

    @Test
    fun eventsEngineAndNotificationCatalogIntegrateDoorbellMissedCleanly() {
        val missed = DoorEventItem(
            id = "ev_missed_1",
            kind = "doorbell_missed",
            title = "رنة جرس فائتة",
            details = "فاتت أثناء عدم الاتصال",
            timestamp = "2027-01-01 12:30:00",
            severity = "warning",
            snapshotUrl = null,
            videoUrl = null
        )
        assertTrue(EventsEngine.isMissedDoorbellEvent(missed))
        assertFalse(EventsEngine.isSuspiciousEvent(missed))
        assertFalse(EventsEngine.isCompactAlertCard(missed))
        assertEquals(TimelineNodeTone.DOORBELL_MISSED, EventsEngine.classifyTimelineNodeTone(missed))
        assertTrue(EventsEngine.matchesCategory(missed, "missed"))
        assertTrue(EventsEngine.matchesCategory(missed, "door"))
        assertFalse(EventsEngine.matchesCategory(missed, "suspicious"))
        assertEquals("رنة فائتة", EventsEngine.categoryArabicLabel(missed.kind, missed.severity))
        assertEquals("فاتت أثناء عدم الاتصال", EventsEngine.formatCleanEventDetails(missed, hasIdentityChip = false))
        assertEquals("رنة جرس فائتة", EventsEngine.formatCleanEventTitle(missed, hasIdentityChip = true))

        val subWithMissed = HeaderContextPolicy.buildEventsSubtitle(
            totalCount = 12,
            mediaCount = 8,
            suspiciousCount = 1,
            isLoading = false,
            missedCount = 3
        )
        assertTrue(subWithMissed.contains("3 فائتة"))
        assertTrue(subWithMissed.contains("1 تنبيه مهم"))

        val spec = NotificationCatalog.buildSpec(
            NotificationEventPayload(
                kind = "doorbell_missed",
                title = "",
                details = "فاتت أثناء عدم الاتصال",
                personName = "خليل"
            )
        )
        assertEquals("doorbell_missed", spec.normalizedKind)
        assertFalse(spec.allowDoorOpenAction)
        assertEquals(NotificationNavTarget.EVENTS_MISSED, spec.primaryNavTarget)
        assertEquals(NotificationNavTarget.EVENTS_MISSED, spec.secondaryActionTarget)
        assertTrue(spec.title.contains("خليل"))

        assertEquals("missed", IntentSecurityPolicy.sanitizeNotificationEventsCategory("MISSED"))
        assertNull(IntentSecurityPolicy.sanitizeNotificationEventsCategory("javascript:alert(1)"))
    }
}
