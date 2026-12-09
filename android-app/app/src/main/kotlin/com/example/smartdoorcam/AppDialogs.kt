package com.example.smartdoorcam

import android.view.View
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Pure unit-testable UI geometry & directional motion helpers for SmartDoorCam.
 * Enforces:
 * 1. Exact concentric corner radii (innerRadius = outerRadius - insetPadding) on nested pills/docks.
 * 2. Guaranteed non-zero spacing (12.dp) between dialog confirmation and cancel buttons.
 * 3. Logical edge-anchored enter/exit slide offsets (bottom prompts enter bottom->up & exit up->bottom).
 */
object UiGeometryMath {
    const val DIALOG_BUTTON_GAP_DP: Float = 12f
    const val DIALOG_BUTTON_HEIGHT_DP: Float = 44f
    const val DOCK_OUTER_RADIUS_DP: Float = 26f
    const val DOCK_INSET_PADDING_DP: Float = 8f

    fun concentricInnerRadiusDp(outerRadiusDp: Float, insetPaddingDp: Float): Float =
        (outerRadiusDp - insetPaddingDp).coerceAtLeast(6f)

    /**
     * Vertical slide offset for edge-anchored floating prompts (SessionExitFloatingBox, etc.).
     * - Bottom dock (navOnTop == false): positive +Y -> enters upward from bottom, exits downward to bottom.
     * - Top dock (navOnTop == true): negative -Y -> enters downward from top, exits upward to top.
     */
    fun sessionPromptSlideOffsetPx(heightPx: Int, navOnTop: Boolean, extraTravelPx: Int = 56): Int {
        val travel = heightPx.coerceAtLeast(0) + extraTravelPx.coerceAtLeast(0)
        return if (navOnTop) -travel else travel
    }
}

/**
 * Pure JVM-testable recovery policy for Android WebView `onRenderProcessGone` events.
 * Prevents silent app termination on OOM kills (`didCrash == false`) while guarding against
 * infinite WebView crash-recreate loops when the renderer crashes repeatedly (`didCrash == true`).
 */
object WebViewRecoveryPolicy {
    const val CRASH_WINDOW_MS: Long = 20_000L
    const val MAX_AUTO_CRASH_RECOVERIES: Int = 1

    fun evaluateRendererGone(
        didCrash: Boolean,
        nowMs: Long,
        lastCrashAtMs: Long,
        recentCrashCount: Int
    ): Pair<Boolean, Int> {
        if (!didCrash) return true to 0
        val nextCount = if (lastCrashAtMs > 0L && (nowMs - lastCrashAtMs) <= CRASH_WINDOW_MS) {
            recentCrashCount + 1
        } else {
            1
        }
        return (nextCount <= MAX_AUTO_CRASH_RECOVERIES) to nextCount
    }
}

/**
 * Unified Frame-0 RTL confirmation, delete, rename, and info dialog for the entire app.
 * Permanently eliminates Material 3 AlertDialog's touching button borders in RTL by rendering
 * an explicit 12.dp-spaced, equal-height (44.dp), balanced action bar with built-in RTL shimmer support.
 */
@Composable
fun SmartActionDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmLabel: String,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    iconTint: Color? = null,
    dismissLabel: String? = "إلغاء",
    onDismissButton: (() -> Unit)? = null,
    isDanger: Boolean = false,
    confirmColor: Color? = null,
    confirmContentColor: Color? = null,
    confirmEnabled: Boolean = true,
    confirmBusy: Boolean = false,
    bodyText: String? = null,
    content: (@Composable ColumnScope.() -> Unit)? = null
) {
    val p = LocalAppPalette.current
    val resolvedIconTint = iconTint ?: if (isDanger) p.dangerRed else p.accentEmerald
    val resolvedConfirmBg = confirmColor ?: if (isDanger) p.dangerRed else p.activePill
    val resolvedConfirmFg = confirmContentColor ?: if (isDanger) Color.White else p.activePillText

    Dialog(
        onDismissRequest = { if (!confirmBusy) onDismiss() },
        properties = DialogProperties(
            dismissOnBackPress = !confirmBusy,
            dismissOnClickOutside = !confirmBusy
        )
    ) {
        // Triple-layer native Frame-0 RTL lock (zero LTR flash on first frame!)
        val dlgView = LocalView.current
        SideEffect {
            if (dlgView.layoutDirection != View.LAYOUT_DIRECTION_RTL) {
                dlgView.layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
        }
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = p.surface,
                border = BorderStroke(1.dp, p.borderStrong),
                shadowElevation = if (p.isDark) 0.dp else 3.dp,
                modifier = modifier.fillMaxWidth().imePadding()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    // Header row (optional circular icon badge + bold title)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (icon != null) {
                            Surface(
                                shape = CircleShape,
                                color = resolvedIconTint.copy(alpha = 0.13f),
                                border = BorderStroke(1.dp, resolvedIconTint.copy(alpha = 0.34f)),
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = resolvedIconTint,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                        Text(
                            text = title,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.5.sp,
                            color = p.textMain,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Body message and/or custom form/details content
                    if (!bodyText.isNullOrBlank()) {
                        Text(
                            text = bodyText,
                            color = p.textMuted,
                            fontSize = 13.sp,
                            lineHeight = 20.sp
                        )
                    }
                    content?.invoke(this)

                    // Guaranteed 12.dp-spaced, symmetric 44.dp-tall action button bar
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(UiGeometryMath.DIALOG_BUTTON_GAP_DP.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = onConfirm,
                            enabled = confirmEnabled && !confirmBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = resolvedConfirmBg,
                                contentColor = resolvedConfirmFg
                            ),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier
                                .weight(1f)
                                .height(UiGeometryMath.DIALOG_BUTTON_HEIGHT_DP.dp)
                                .rtlButtonShimmer(busy = confirmBusy, shape = RoundedCornerShape(12.dp))
                        ) {
                            Text(
                                text = confirmLabel,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (dismissLabel != null) {
                            OutlinedButton(
                                onClick = onDismissButton ?: onDismiss,
                                enabled = !confirmBusy,
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, p.borderStrong),
                                colors = ButtonDefaults.outlinedButtonColors(
                                    containerColor = p.surface2,
                                    contentColor = p.textMain
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(UiGeometryMath.DIALOG_BUTTON_HEIGHT_DP.dp)
                            ) {
                                Text(
                                    text = dismissLabel,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = p.textMain,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Non-inline RecomposeScope boundary isolating dialog, modal, dropdown, and filter-tray state reads
 * so toggling popups NEVER recomposes the enclosing page or feed behind them.
 */
@Composable
internal fun DialogOverlayScope(content: @Composable () -> Unit) {
    content()
}

