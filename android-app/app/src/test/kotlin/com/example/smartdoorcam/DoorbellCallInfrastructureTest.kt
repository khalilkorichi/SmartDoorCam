package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DoorbellCallInfrastructureTest {

    @Test
    fun fullScreenCallPolicyHandlesAndroid10Through15AndGracefulFallback() {
        // Android 10..13 (API 29..33): no special Android 14 grant required
        assertFalse(FullScreenCallPolicy.requiresSpecialRuntimeGrant(33))
        assertTrue(FullScreenCallPolicy.shouldAttachFullScreenIntent(33, userEnabledFullScreen = true, osCanUseFullScreenIntent = false))
        assertFalse(FullScreenCallPolicy.shouldAttachFullScreenIntent(33, userEnabledFullScreen = false, osCanUseFullScreenIntent = true))
        assertFalse(FullScreenCallPolicy.shouldShowOneTimePermissionPrompt(33, userEnabledFullScreen = true, osCanUseFullScreenIntent = false, alreadyPromptedOnce = false))

        // Android 14..15+ (API 34..36): strictly obeys live canUseFullScreenIntent()
        assertTrue(FullScreenCallPolicy.requiresSpecialRuntimeGrant(34))
        assertTrue(FullScreenCallPolicy.requiresSpecialRuntimeGrant(35))
        assertTrue(FullScreenCallPolicy.shouldAttachFullScreenIntent(35, userEnabledFullScreen = true, osCanUseFullScreenIntent = true))
        assertFalse(FullScreenCallPolicy.shouldAttachFullScreenIntent(35, userEnabledFullScreen = true, osCanUseFullScreenIntent = false))

        // One-time prompt shown ONLY when API >= 34, feature enabled, permission denied, and not yet prompted
        assertTrue(FullScreenCallPolicy.shouldShowOneTimePermissionPrompt(34, userEnabledFullScreen = true, osCanUseFullScreenIntent = false, alreadyPromptedOnce = false))
        assertFalse(FullScreenCallPolicy.shouldShowOneTimePermissionPrompt(34, userEnabledFullScreen = true, osCanUseFullScreenIntent = false, alreadyPromptedOnce = true))
        assertFalse(FullScreenCallPolicy.shouldShowOneTimePermissionPrompt(34, userEnabledFullScreen = true, osCanUseFullScreenIntent = true, alreadyPromptedOnce = false))
        assertFalse(FullScreenCallPolicy.shouldShowOneTimePermissionPrompt(34, userEnabledFullScreen = false, osCanUseFullScreenIntent = false, alreadyPromptedOnce = false))

        // Arabic status labels contain zero emojis
        val labels = listOf(
            FullScreenCallPolicy.statusArabicLabel(33, true),
            FullScreenCallPolicy.statusArabicLabel(35, true),
            FullScreenCallPolicy.statusArabicLabel(35, false)
        )
        val emojiRe = Regex("""[\uD83C-\uDBFF][\uDC00-\uDFFF]|[\u2600-\u27BF]""")
        for (l in labels) {
            assertTrue(l.isNotBlank())
            assertFalse("Status label must contain zero emojis: $l", emojiRe.containsMatchIn(l))
        }
    }

    @Test
    fun notificationPlanMaintainsCallStyleFsiInvariantMuteAudioStopAndRemainingTimeout() {
        val t0 = 1_000_000L

        // 1. Initial ring with full-screen enabled
        val initial = DoorbellCallNotificationPolicy.computePlan(
            allowFullScreen = true,
            muted = false,
            silentUpdate = false,
            startedAtMs = t0,
            timeoutSeconds = 40,
            nowMs = t0
        )
        assertFalse(initial.expired)
        assertEquals(40_000L, initial.remainingTimeoutMs)
        assertTrue(initial.useCallStyle)
        assertTrue(initial.attachFullScreenIntent)
        assertFalse(initial.onlyAlertOnce)
        assertFalse(initial.silent)
        assertTrue(initial.insistent)

        // 2. Photo/name arrival at t+3s MUST keep FSI attached (Android 14-16 CallStyle validation),
        //    keep FLAG_INSISTENT, set onlyAlertOnce=true, and decrement remaining timeout to 37s!
        val photoUpdate = DoorbellCallNotificationPolicy.computePlan(
            allowFullScreen = true,
            muted = false,
            silentUpdate = true,
            startedAtMs = t0,
            timeoutSeconds = 40,
            nowMs = t0 + 3_000L
        )
        assertFalse(photoUpdate.expired)
        assertEquals(37_000L, photoUpdate.remainingTimeoutMs)
        assertTrue(photoUpdate.useCallStyle)
        assertTrue(photoUpdate.attachFullScreenIntent)
        assertTrue(photoUpdate.onlyAlertOnce)
        assertFalse(photoUpdate.silent)
        assertTrue(photoUpdate.insistent)

        // 3. Muted MUST set onlyAlertOnce=false + silent=true + insistent=false so AOSP NMS stops audio/vibration!
        val muted = DoorbellCallNotificationPolicy.computePlan(
            allowFullScreen = true,
            muted = true,
            silentUpdate = true,
            startedAtMs = t0,
            timeoutSeconds = 40,
            nowMs = t0 + 10_000L
        )
        assertFalse(muted.expired)
        assertEquals(30_000L, muted.remainingTimeoutMs)
        assertTrue(muted.useCallStyle)
        assertTrue(muted.attachFullScreenIntent)
        assertFalse(muted.onlyAlertOnce)
        assertTrue(muted.silent)
        assertFalse(muted.insistent)

        // 4. allowFullScreen = false uses non-CallStyle heads-up notification with zero FSI
        val noFsi = DoorbellCallNotificationPolicy.computePlan(
            allowFullScreen = false,
            muted = false,
            silentUpdate = false,
            startedAtMs = t0,
            timeoutSeconds = 35,
            nowMs = t0 + 5_000L
        )
        assertFalse(noFsi.expired)
        assertEquals(30_000L, noFsi.remainingTimeoutMs)
        assertFalse(noFsi.useCallStyle)
        assertFalse(noFsi.attachFullScreenIntent)
        assertTrue(noFsi.insistent)

        // 5. Expired call returns expired=true & remainingTimeoutMs=0
        val expired = DoorbellCallNotificationPolicy.computePlan(
            allowFullScreen = true,
            muted = false,
            silentUpdate = true,
            startedAtMs = t0,
            timeoutSeconds = 40,
            nowMs = t0 + 40_000L
        )
        assertTrue(expired.expired)
        assertEquals(0L, expired.remainingTimeoutMs)
    }

    @Test
    fun intentSecurityPolicyValidatesDoorbellAnswerAndShowPayloadsAndRejectsAllUriGrantFlags() {
        assertEquals(
            "call_1765200000_1",
            IntentSecurityPolicy.validateDoorbellAnswerPayload(
                action = IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL,
                callId = "call_1765200000_1",
                flags = 0
            )
        )
        assertEquals(
            "call_1765200000_2",
            IntentSecurityPolicy.validateDoorbellShowPayload(
                action = IntentSecurityPolicy.ACTION_SHOW_DOORBELL_CALL,
                callId = "call_1765200000_2",
                flags = 0
            )
        )

        // Wrong action rejected
        assertNull(IntentSecurityPolicy.validateDoorbellAnswerPayload("android.intent.action.VIEW", "call_1", 0))
        assertNull(IntentSecurityPolicy.validateDoorbellShowPayload("android.intent.action.VIEW", "call_1", 0))

        // Recents history replay rejected
        assertNull(
            IntentSecurityPolicy.validateDoorbellAnswerPayload(
                IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL,
                "call_1",
                IntentSecurityPolicy.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            )
        )
        assertNull(
            IntentSecurityPolicy.validateDoorbellShowPayload(
                IntentSecurityPolicy.ACTION_SHOW_DOORBELL_CALL,
                "call_1",
                IntentSecurityPolicy.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            )
        )

        // ALL 4 forbidden URI grant flags rejected
        val allUriFlags = listOf(
            IntentSecurityPolicy.FLAG_GRANT_READ_URI_PERMISSION,
            IntentSecurityPolicy.FLAG_GRANT_WRITE_URI_PERMISSION,
            IntentSecurityPolicy.FLAG_GRANT_PERSISTABLE_URI_PERMISSION,
            IntentSecurityPolicy.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
        for (flag in allUriFlags) {
            assertNull("Answer must reject URI flag $flag", IntentSecurityPolicy.validateDoorbellAnswerPayload(IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL, "call_1", flag))
            assertNull("Show must reject URI flag $flag", IntentSecurityPolicy.validateDoorbellShowPayload(IntentSecurityPolicy.ACTION_SHOW_DOORBELL_CALL, "call_1", flag))
        }

        // Blank, control-char, path-traversal, or oversized callId rejected
        assertNull(IntentSecurityPolicy.validateDoorbellAnswerPayload(IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL, "", 0))
        assertNull(IntentSecurityPolicy.validateDoorbellAnswerPayload(IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL, "../evil", 0))
        assertNull(IntentSecurityPolicy.validateDoorbellAnswerPayload(IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL, "a".repeat(65), 0))

        // Privacy-by-default mic mute policy on validated Answer Intent (even if extra passes false!)
        val validatedMuted = IntentSecurityPolicy.validateDoorbellAnswerWithMicPolicy(
            action = IntentSecurityPolicy.ACTION_ANSWER_DOORBELL_CALL,
            callId = "call_1765200000_9",
            flags = 0,
            startMicMutedExtra = false
        )
        assertEquals("call_1765200000_9", validatedMuted?.callId)
        assertTrue(validatedMuted?.startMicMuted == true)
        assertNull(
            IntentSecurityPolicy.validateDoorbellAnswerWithMicPolicy(
                action = "android.intent.action.VIEW",
                callId = "call_1765200000_9",
                flags = 0,
                startMicMutedExtra = true
            )
        )
    }

    @Test
    fun doorSecurityGateBlocksDoorOpenWhenAppLockIsCurrentlyLockedEvenIfRequireDoorAuthIsFalse() {
        // Phone unlocked, Wi-Fi, safeHold=false, requireAuthForDoorOpen=false, BUT AppLock is currently locked!
        assertEquals(
            DoorSecurityGate.REASON_APP_LOCK,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = false,
                confirmOnCellular = true,
                isCellularNetwork = false,
                appLockRequiresDoorAuth = false,
                appCurrentlyLocked = true
            )
        )

        // When AppLock is unlocked and all other gates are clear -> immediate 1-tap open allowed (null)
        assertNull(
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = false,
                safeHoldToOpen = false,
                confirmOnCellular = true,
                isCellularNetwork = false,
                appLockRequiresDoorAuth = false,
                appCurrentlyLocked = false
            )
        )

        // Lockscreen always wins with REASON_LOCKED
        assertEquals(
            DoorSecurityGate.REASON_LOCKED,
            DoorSecurityGate.evaluateConfirmationReason(
                deviceLocked = true,
                safeHoldToOpen = false,
                confirmOnCellular = false,
                isCellularNetwork = false,
                appLockRequiresDoorAuth = false,
                appCurrentlyLocked = true
            )
        )
    }
}
