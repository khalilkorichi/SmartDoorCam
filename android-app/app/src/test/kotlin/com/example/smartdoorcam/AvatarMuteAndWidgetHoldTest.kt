package com.example.smartdoorcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class AvatarMuteAndWidgetHoldTest {

    // ==================== 1. Smart Square Portrait Crop Geometry ====================
    @Test
    fun computeSmartSquarePortraitCrop_centersAroundDetectedFaceWithHeadroomAndClampsBounds() {
        val (left, top, side) = DoorRepository.computeSmartSquarePortraitCrop(
            srcW = 1200,
            srcH = 800,
            faceX = 500f,
            faceY = 250f,
            faceW = 200f,
            faceH = 200f
        )
        assertEquals(430, side) // 200 * 2.15
        assertTrue("left=$left must be within [0, ${1200 - side}]", left in 0..(1200 - side))
        assertTrue("top=$top must be within [0, ${800 - side}]", top in 0..(800 - side))
        // Face center (600, 350) must be cleanly inside cropped square
        assertTrue(600f >= left && 600f <= left + side)
        assertTrue(350f >= top && 350f <= top + side)
    }

    @Test
    fun computeSmartSquarePortraitCrop_fallsBackToCenteredSquareWhenNoFaceDetected() {
        val (left, top, side) = DoorRepository.computeSmartSquarePortraitCrop(
            srcW = 1000,
            srcH = 600
        )
        assertEquals(600, side)
        assertEquals(200, left)
        assertEquals(0, top)

        val (pLeft, pTop, pSide) = DoorRepository.computeSmartSquarePortraitCrop(
            srcW = 500,
            srcH = 900
        )
        assertEquals(500, pSide)
        assertEquals(0, pLeft)
        assertEquals(200, pTop)
    }

    // ==================== 2. Doorbell CallStyle Mute Button Contrast Fix ====================
    @Test
    fun resolveCallStyleMuteActionTextColor_usesHighContrastDarkTextOnSamsungAndLightPills() {
        val darkCharcoal = 0xFF111827.toInt()
        val lightSlate = 0xFFF8FAFC.toInt()

        // Samsung One UI draws a solid white 3rd CallStyle pill in BOTH Dark and Light modes!
        assertEquals(darkCharcoal, DoorbellCallEngine.resolveCallStyleMuteActionTextColor("samsung", isNightMode = true))
        assertEquals(darkCharcoal, DoorbellCallEngine.resolveCallStyleMuteActionTextColor("Samsung", isNightMode = false))
        assertEquals(darkCharcoal, DoorbellCallEngine.resolveCallStyleMuteActionTextColor("Xiaomi", isNightMode = true))
        assertEquals(darkCharcoal, DoorbellCallEngine.resolveCallStyleMuteActionTextColor("OPPO", isNightMode = true))
        assertEquals(darkCharcoal, DoorbellCallEngine.resolveCallStyleMuteActionTextColor("HONOR", isNightMode = true))

        // Light mode on all OEMs uses crisp dark charcoal
        assertEquals(darkCharcoal, DoorbellCallEngine.resolveCallStyleMuteActionTextColor("Google", isNightMode = false))

        // Stock AOSP / Pixel Dark Mode uses dark neutral pill -> light slate text
        assertEquals(lightSlate, DoorbellCallEngine.resolveCallStyleMuteActionTextColor("Google", isNightMode = true))
    }

    // ==================== 3. Home Widget 2-Second Hold-to-Fill Policy ====================
    @Test
    fun widgetHoldPolicy_detectsSystemLocaleDirectionAccurately() {
        assertTrue(WidgetHoldPolicy.isSystemLocaleRtl(Locale.forLanguageTag("ar")))
        assertTrue(WidgetHoldPolicy.isSystemLocaleRtl(Locale.forLanguageTag("ar-DZ")))
        assertTrue(WidgetHoldPolicy.isSystemLocaleRtl(Locale.forLanguageTag("fa-IR")))
        assertTrue(WidgetHoldPolicy.isSystemLocaleRtl(Locale.forLanguageTag("ur-PK")))
        assertFalse(WidgetHoldPolicy.isSystemLocaleRtl(Locale.forLanguageTag("en-US")))
        assertFalse(WidgetHoldPolicy.isSystemLocaleRtl(Locale.forLanguageTag("fr-FR")))
        assertFalse(WidgetHoldPolicy.isSystemLocaleRtl(Locale.forLanguageTag("es-ES")))
    }

    @Test
    fun widgetHoldPolicy_computesExactRightToLeftAndLeftToRightFillBounds() {
        // RTL system language -> fills Right (300) -> Left (0)
        val (rtlLeft25, rtlRight25) = WidgetHoldPolicy.computeFillRect(300f, 0.25f, fillRightToLeft = true)
        assertEquals(225f, rtlLeft25, 0.01f)
        assertEquals(300f, rtlRight25, 0.01f)
        assertEquals(225f, WidgetHoldPolicy.computeLeadingEdgeX(300f, 0.25f, fillRightToLeft = true), 0.01f)

        val (rtlLeftFull, rtlRightFull) = WidgetHoldPolicy.computeFillRect(300f, 1f, fillRightToLeft = true)
        assertEquals(0f, rtlLeftFull, 0.01f)
        assertEquals(300f, rtlRightFull, 0.01f)

        // LTR system language -> fills Left (0) -> Right (300)
        val (ltrLeft25, ltrRight25) = WidgetHoldPolicy.computeFillRect(300f, 0.25f, fillRightToLeft = false)
        assertEquals(0f, ltrLeft25, 0.01f)
        assertEquals(75f, ltrRight25, 0.01f)
        assertEquals(75f, WidgetHoldPolicy.computeLeadingEdgeX(300f, 0.25f, fillRightToLeft = false), 0.01f)

        val (ltrLeftFull, ltrRightFull) = WidgetHoldPolicy.computeFillRect(300f, 1f, fillRightToLeft = false)
        assertEquals(0f, ltrLeftFull, 0.01f)
        assertEquals(300f, ltrRightFull, 0.01f)
    }

    @Test
    fun widgetHoldPolicy_formatsArabicCountdownAndEnforcesSecurityGates() {
        assertEquals(2_000L, WidgetHoldPolicy.HOLD_DURATION_MS)
        assertEquals("2.0ث", WidgetHoldPolicy.formatRemainingArabic(0f))
        assertEquals("1.0ث", WidgetHoldPolicy.formatRemainingArabic(0.5f))
        assertEquals("0.0ث", WidgetHoldPolicy.formatRemainingArabic(1f))

        assertEquals(
            WidgetHoldGate.LOCKED_KEYGUARD,
            WidgetHoldPolicy.evaluateGate(deviceLocked = true, appLockRequiresDoorAuth = false, appCurrentlyLocked = false)
        )
        assertEquals(
            WidgetHoldGate.REQUIRE_APP_LOCK,
            WidgetHoldPolicy.evaluateGate(deviceLocked = false, appLockRequiresDoorAuth = true, appCurrentlyLocked = false)
        )
        assertEquals(
            WidgetHoldGate.READY_FOR_HOLD,
            WidgetHoldPolicy.evaluateGate(deviceLocked = false, appLockRequiresDoorAuth = false, appCurrentlyLocked = false)
        )

        // Intent security guard blocks Recents replay and URI-grant flags on DoorWidgetHoldActivity
        assertTrue(IntentSecurityPolicy.validateWidgetHoldPayload(IntentSecurityPolicy.ACTION_WIDGET_HOLD_OPEN_DOOR, 0))
        assertFalse(IntentSecurityPolicy.validateWidgetHoldPayload("evil.ACTION", 0))
        assertFalse(
            IntentSecurityPolicy.validateWidgetHoldPayload(
                IntentSecurityPolicy.ACTION_WIDGET_HOLD_OPEN_DOOR,
                IntentSecurityPolicy.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
            )
        )
        assertFalse(
            IntentSecurityPolicy.validateWidgetHoldPayload(
                IntentSecurityPolicy.ACTION_WIDGET_HOLD_OPEN_DOOR,
                IntentSecurityPolicy.FLAG_GRANT_READ_URI_PERMISSION
            )
        )
    }
}
