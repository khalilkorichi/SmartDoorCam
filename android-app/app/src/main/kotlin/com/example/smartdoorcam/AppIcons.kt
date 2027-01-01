package com.example.smartdoorcam

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Crisp 24x24 Lucide-style vector SVG icons mirrored directly from the Windows Rust UI.
 * Zero emojis anywhere in the Android app.
 */
object AppIcons {
    private val strokeBrush = SolidColor(Color.White)

    private fun svgIcon(name: String, block: ImageVector.Builder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f
        ).apply(block).build()

    private fun ImageVector.Builder.strokePath(
        strokeWidth: Float = 1.9f,
        block: PathBuilder.() -> Unit
    ) {
        path(
            fill = null,
            stroke = strokeBrush,
            strokeLineWidth = strokeWidth,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = block
        )
    }

    val Home: ImageVector by lazy {
        svgIcon("Home") {
            strokePath {
                moveTo(3f, 10.5f)
                lineTo(12f, 3f)
                lineTo(21f, 10.5f)
                verticalLineTo(20f)
                arcTo(1f, 1f, 0f, false, true, 20f, 21f)
                horizontalLineTo(15f)
                verticalLineTo(15f)
                horizontalLineTo(9f)
                verticalLineTo(21f)
                horizontalLineTo(4f)
                arcTo(1f, 1f, 0f, false, true, 3f, 20f)
                close()
            }
        }
    }

    val Bell: ImageVector by lazy {
        svgIcon("Bell") {
            strokePath {
                moveTo(18f, 8f)
                arcTo(6f, 6f, 0f, false, false, 6f, 8f)
                curveTo(6f, 15f, 3f, 17f, 3f, 17f)
                horizontalLineTo(21f)
                reflectiveCurveTo(18f, 15f, 18f, 8f)
            }
            strokePath {
                moveTo(13.73f, 21f)
                arcTo(2f, 2f, 0f, false, true, 10.27f, 21f)
            }
        }
    }

    val FaceScan: ImageVector by lazy {
        svgIcon("FaceScan") {
            strokePath {
                moveTo(3f, 7f); verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 5f, 3f); horizontalLineTo(7f)
                moveTo(17f, 3f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 5f); verticalLineTo(7f)
                moveTo(21f, 17f); verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 19f, 21f); horizontalLineTo(17f)
                moveTo(7f, 21f); horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 19f); verticalLineTo(17f)
            }
            strokePath {
                moveTo(14.6f, 10f)
                arcTo(2.6f, 2.6f, 0f, true, true, 9.4f, 10f)
                arcTo(2.6f, 2.6f, 0f, true, true, 14.6f, 10f)
            }
            strokePath {
                moveTo(8.5f, 17f)
                arcTo(4.5f, 4.5f, 0f, false, true, 15.5f, 17f)
            }
        }
    }

    val CalendarClock: ImageVector by lazy {
        svgIcon("CalendarClock") {
            strokePath {
                moveTo(5f, 4f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 6f)
                verticalLineTo(20f); arcTo(2f, 2f, 0f, false, true, 19f, 22f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 20f)
                verticalLineTo(6f); arcTo(2f, 2f, 0f, false, true, 5f, 4f); close()
                moveTo(16f, 2f); verticalLineTo(6f)
                moveTo(8f, 2f); verticalLineTo(6f)
                moveTo(3f, 10f); horizontalLineTo(21f)
                moveTo(12f, 13f); verticalLineTo(16f); lineTo(14f, 17.5f)
            }
        }
    }

    val ShieldAlert: ImageVector by lazy {
        svgIcon("ShieldAlert") {
            strokePath {
                moveTo(12f, 22f)
                reflectiveCurveTo(20f, 18f, 20f, 12f)
                verticalLineTo(5f)
                lineTo(12f, 2f)
                lineTo(4f, 5f)
                verticalLineTo(12f)
                curveTo(4f, 18f, 12f, 22f, 12f, 22f)
                close()
                moveTo(12f, 8f); verticalLineTo(12.5f)
                moveTo(12f, 16f); horizontalLineTo(12.01f)
            }
        }
    }

    val ShieldCheck: ImageVector by lazy {
        svgIcon("ShieldCheck") {
            strokePath {
                moveTo(12f, 22f)
                reflectiveCurveTo(20f, 18f, 20f, 12f)
                verticalLineTo(5f)
                lineTo(12f, 2f)
                lineTo(4f, 5f)
                verticalLineTo(12f)
                curveTo(4f, 18f, 12f, 22f, 12f, 22f)
                close()
                moveTo(9f, 12f)
                lineTo(11f, 14f)
                lineTo(15f, 10f)
            }
        }
    }

    val Film: ImageVector by lazy {
        svgIcon("Film") {
            strokePath {
                moveTo(4f, 3f); horizontalLineTo(20f); arcTo(2f, 2f, 0f, false, true, 22f, 5f)
                verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 20f, 21f)
                horizontalLineTo(4f); arcTo(2f, 2f, 0f, false, true, 2f, 19f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 4f, 3f); close()
                moveTo(7f, 3f); verticalLineTo(21f)
                moveTo(17f, 3f); verticalLineTo(21f)
                moveTo(10f, 9f); lineTo(15f, 12f); lineTo(10f, 15f); close()
            }
        }
    }

    val Settings: ImageVector by lazy {
        svgIcon("Settings") {
            strokePath {
                moveTo(15f, 12f)
                arcTo(3f, 3f, 0f, true, true, 9f, 12f)
                arcTo(3f, 3f, 0f, true, true, 15f, 12f)
            }
            strokePath {
                moveTo(12f, 2f); verticalLineTo(4.5f)
                moveTo(12f, 19.5f); verticalLineTo(22f)
                moveTo(4.93f, 4.93f); lineTo(6.7f, 6.7f)
                moveTo(17.3f, 17.3f); lineTo(19.07f, 19.07f)
                moveTo(2f, 12f); horizontalLineTo(4.5f)
                moveTo(19.5f, 12f); horizontalLineTo(22f)
                moveTo(4.93f, 19.07f); lineTo(6.7f, 17.3f)
                moveTo(17.3f, 6.7f); lineTo(19.07f, 4.93f)
                moveTo(19.5f, 12f)
                arcTo(7.5f, 7.5f, 0f, true, true, 4.5f, 12f)
                arcTo(7.5f, 7.5f, 0f, true, true, 19.5f, 12f)
            }
        }
    }

    val Mic: ImageVector by lazy {
        svgIcon("Mic") {
            strokePath {
                moveTo(12f, 2f)
                arcTo(3f, 3f, 0f, false, false, 9f, 5f)
                verticalLineTo(11f)
                arcTo(3f, 3f, 0f, false, false, 15f, 11f)
                verticalLineTo(5f)
                arcTo(3f, 3f, 0f, false, false, 12f, 2f)
                close()
                moveTo(19f, 10f); verticalLineTo(11f)
                arcTo(7f, 7f, 0f, false, true, 5f, 11f); verticalLineTo(10f)
                moveTo(12f, 18f); verticalLineTo(22f)
                moveTo(8f, 22f); horizontalLineTo(16f)
            }
        }
    }

    val MicOff: ImageVector by lazy {
        svgIcon("MicOff") {
            strokePath {
                moveTo(2f, 2f); lineTo(22f, 22f)
                moveTo(15f, 9.34f); verticalLineTo(5f)
                arcTo(3f, 3f, 0f, false, false, 9.68f, 3.12f)
                moveTo(9f, 9f); verticalLineTo(11f)
                arcTo(3f, 3f, 0f, false, false, 14.12f, 13.12f)
                moveTo(17f, 16.95f)
                arcTo(7f, 7f, 0f, false, true, 5f, 11f); verticalLineTo(10f)
                moveTo(19f, 10f); verticalLineTo(11f)
                arcTo(7f, 7f, 0f, false, true, 18.88f, 12.25f)
                moveTo(12f, 18f); verticalLineTo(22f)
                moveTo(8f, 22f); horizontalLineTo(16f)
            }
        }
    }

    val Phone: ImageVector by lazy {
        svgIcon("Phone") {
            strokePath(strokeWidth = 2.0f) {
                moveTo(22f, 16.92f)
                verticalLineTo(19.92f)
                arcTo(2f, 2f, 0f, false, true, 19.82f, 21.92f)
                arcTo(19.79f, 19.79f, 0f, false, true, 11.19f, 18.85f)
                arcTo(19.5f, 19.5f, 0f, false, true, 5.19f, 12.85f)
                arcTo(19.79f, 19.79f, 0f, false, true, 2.12f, 4.18f)
                arcTo(2f, 2f, 0f, false, true, 4.11f, 2f)
                horizontalLineTo(7.11f)
                arcTo(2f, 2f, 0f, false, true, 9.11f, 3.72f)
                curveTo(9.24f, 4.68f, 9.47f, 5.62f, 9.81f, 6.53f)
                arcTo(2f, 2f, 0f, false, true, 9.36f, 8.64f)
                lineTo(8.09f, 9.91f)
                arcTo(16f, 16f, 0f, false, false, 14.09f, 15.91f)
                lineTo(15.36f, 14.64f)
                arcTo(2f, 2f, 0f, false, true, 17.47f, 14.19f)
                curveTo(18.38f, 14.53f, 19.32f, 14.76f, 20.28f, 14.89f)
                arcTo(2f, 2f, 0f, false, true, 22f, 16.92f)
                close()
            }
        }
    }

    val PhoneOff: ImageVector by lazy {
        svgIcon("PhoneOff") {
            strokePath(strokeWidth = 2.0f) {
                moveTo(22.5f, 11.8f)
                curveTo(19.6f, 9.3f, 15.95f, 7.9f, 12f, 7.9f)
                curveTo(8.05f, 7.9f, 4.4f, 9.3f, 1.5f, 11.8f)
                arcTo(1.8f, 1.8f, 0f, false, false, 1.3f, 14.2f)
                lineTo(2.9f, 15.8f)
                arcTo(1.8f, 1.8f, 0f, false, false, 5.2f, 16.0f)
                lineTo(7.4f, 14.4f)
                arcTo(1.8f, 1.8f, 0f, false, false, 8.1f, 12.9f)
                verticalLineTo(11.4f)
                curveTo(9.35f, 11.05f, 10.65f, 10.85f, 12f, 10.85f)
                curveTo(13.35f, 10.85f, 14.65f, 11.05f, 15.9f, 11.4f)
                verticalLineTo(12.9f)
                arcTo(1.8f, 1.8f, 0f, false, false, 16.6f, 14.4f)
                lineTo(18.8f, 16.0f)
                arcTo(1.8f, 1.8f, 0f, false, false, 21.1f, 15.8f)
                lineTo(22.7f, 14.2f)
                arcTo(1.8f, 1.8f, 0f, false, false, 22.5f, 11.8f)
                close()
            }
        }
    }

    val PhoneMissed: ImageVector by lazy {
        svgIcon("PhoneMissed") {
            strokePath(strokeWidth = 1.9f) {
                moveTo(22f, 16.92f)
                verticalLineTo(19.92f)
                arcTo(2f, 2f, 0f, false, true, 19.82f, 21.92f)
                arcTo(19.79f, 19.79f, 0f, false, true, 11.19f, 18.85f)
                arcTo(19.5f, 19.5f, 0f, false, true, 5.19f, 12.85f)
                arcTo(19.79f, 19.79f, 0f, false, true, 2.12f, 4.18f)
                arcTo(2f, 2f, 0f, false, true, 4.11f, 2f)
                horizontalLineTo(7.11f)
                arcTo(2f, 2f, 0f, false, true, 9.11f, 3.72f)
                curveTo(9.24f, 4.68f, 9.47f, 5.62f, 9.81f, 6.53f)
                arcTo(2f, 2f, 0f, false, true, 9.36f, 8.64f)
                lineTo(8.09f, 9.91f)
                arcTo(16f, 16f, 0f, false, false, 14.09f, 15.91f)
                lineTo(15.36f, 14.64f)
                arcTo(2f, 2f, 0f, false, true, 17.47f, 14.19f)
                curveTo(18.38f, 14.53f, 19.32f, 14.76f, 20.28f, 14.89f)
                arcTo(2f, 2f, 0f, false, true, 22f, 16.92f)
                close()
            }
            strokePath(strokeWidth = 2.0f) {
                moveTo(22f, 3f); lineTo(16f, 9f); lineTo(12f, 5f)
                moveTo(12f, 9f); verticalLineTo(5f); horizontalLineTo(16f)
            }
        }
    }

    val Video: ImageVector by lazy {
        svgIcon("Video") {
            strokePath {
                moveTo(23f, 7f); lineTo(16f, 12f); lineTo(23f, 17f); close()
                moveTo(3f, 5f); horizontalLineTo(14f); arcTo(2f, 2f, 0f, false, true, 16f, 7f)
                verticalLineTo(17f); arcTo(2f, 2f, 0f, false, true, 14f, 19f)
                horizontalLineTo(3f); arcTo(2f, 2f, 0f, false, true, 1f, 17f)
                verticalLineTo(7f); arcTo(2f, 2f, 0f, false, true, 3f, 5f); close()
            }
        }
    }

    val Camera: ImageVector by lazy {
        svgIcon("Camera") {
            strokePath {
                moveTo(23f, 19f); arcTo(2f, 2f, 0f, false, true, 21f, 21f)
                horizontalLineTo(3f); arcTo(2f, 2f, 0f, false, true, 1f, 19f)
                verticalLineTo(8f); arcTo(2f, 2f, 0f, false, true, 3f, 6f)
                horizontalLineTo(7f); lineTo(9f, 3f); horizontalLineTo(15f); lineTo(17f, 6f)
                horizontalLineTo(21f); arcTo(2f, 2f, 0f, false, true, 23f, 8f); close()
            }
            strokePath {
                moveTo(16f, 13f)
                arcTo(4f, 4f, 0f, true, true, 8f, 13f)
                arcTo(4f, 4f, 0f, true, true, 16f, 13f)
            }
        }
    }

    val Play: ImageVector by lazy {
        svgIcon("Play") {
            strokePath {
                moveTo(6f, 4f); lineTo(20f, 12f); lineTo(6f, 20f); close()
            }
        }
    }

    val Pause: ImageVector by lazy {
        svgIcon("Pause") {
            strokePath {
                moveTo(6f, 4f); horizontalLineTo(10f); verticalLineTo(20f); horizontalLineTo(6f); close()
                moveTo(14f, 4f); horizontalLineTo(18f); verticalLineTo(20f); horizontalLineTo(14f); close()
            }
        }
    }

    val VolumeOn: ImageVector by lazy {
        svgIcon("VolumeOn") {
            strokePath {
                moveTo(11f, 5f); lineTo(6f, 9f); horizontalLineTo(2f); verticalLineTo(15f)
                horizontalLineTo(6f); lineTo(11f, 19f); close()
                moveTo(15.54f, 8.46f); arcTo(5f, 5f, 0f, false, true, 15.54f, 15.54f)
                moveTo(19.07f, 4.93f); arcTo(10f, 10f, 0f, false, true, 19.07f, 19.07f)
            }
        }
    }

    val VolumeOff: ImageVector by lazy {
        svgIcon("VolumeOff") {
            strokePath {
                moveTo(11f, 5f); lineTo(6f, 9f); horizontalLineTo(2f); verticalLineTo(15f)
                horizontalLineTo(6f); lineTo(11f, 19f); close()
                moveTo(23f, 9f); lineTo(17f, 15f)
                moveTo(17f, 9f); lineTo(23f, 15f)
            }
        }
    }

    val Refresh: ImageVector by lazy {
        svgIcon("Refresh") {
            strokePath {
                moveTo(23f, 4f); verticalLineTo(10f); horizontalLineTo(17f)
                moveTo(20.49f, 15f); arcTo(9f, 9f, 0f, true, true, 18.37f, 5.64f); lineTo(23f, 10f)
            }
        }
    }

    val Maximize: ImageVector by lazy {
        svgIcon("Maximize") {
            strokePath {
                moveTo(15f, 3f); horizontalLineTo(21f); verticalLineTo(9f)
                moveTo(9f, 21f); horizontalLineTo(3f); verticalLineTo(15f)
                moveTo(21f, 3f); lineTo(14f, 10f)
                moveTo(3f, 21f); lineTo(10f, 14f)
            }
        }
    }

    val Minimize: ImageVector by lazy {
        svgIcon("Minimize") {
            strokePath {
                moveTo(4f, 14f); horizontalLineTo(10f); verticalLineTo(20f)
                moveTo(20f, 10f); horizontalLineTo(14f); verticalLineTo(4f)
                moveTo(14f, 10f); lineTo(21f, 3f)
                moveTo(3f, 21f); lineTo(10f, 14f)
            }
        }
    }

    val LockOpen: ImageVector by lazy {
        svgIcon("LockOpen") {
            strokePath {
                moveTo(5f, 11f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 13f)
                verticalLineTo(20f); arcTo(2f, 2f, 0f, false, true, 19f, 22f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 20f)
                verticalLineTo(13f); arcTo(2f, 2f, 0f, false, true, 5f, 11f); close()
                moveTo(7f, 11f); verticalLineTo(7f); arcTo(5f, 5f, 0f, false, true, 16.9f, 6f)
            }
        }
    }

    val Lock: ImageVector by lazy {
        svgIcon("Lock") {
            strokePath {
                moveTo(5f, 11f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 13f)
                verticalLineTo(20f); arcTo(2f, 2f, 0f, false, true, 19f, 22f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 20f)
                verticalLineTo(13f); arcTo(2f, 2f, 0f, false, true, 5f, 11f); close()
                moveTo(7f, 11f); verticalLineTo(7f); arcTo(5f, 5f, 0f, false, true, 17f, 7f); verticalLineTo(11f)
            }
        }
    }

    val Wifi: ImageVector by lazy {
        svgIcon("Wifi") {
            strokePath {
                moveTo(5f, 12.55f); arcTo(11f, 11f, 0f, false, true, 19.08f, 12.55f)
                moveTo(8.53f, 16.11f); arcTo(6f, 6f, 0f, false, true, 15.48f, 16.11f)
                moveTo(12f, 20f); horizontalLineTo(12.01f)
            }
        }
    }

    val Monitor: ImageVector by lazy {
        svgIcon("Monitor") {
            strokePath {
                moveTo(4f, 3f); horizontalLineTo(20f); arcTo(2f, 2f, 0f, false, true, 22f, 5f)
                verticalLineTo(15f); arcTo(2f, 2f, 0f, false, true, 20f, 17f)
                horizontalLineTo(4f); arcTo(2f, 2f, 0f, false, true, 2f, 15f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 4f, 3f); close()
                moveTo(8f, 21f); horizontalLineTo(16f)
                moveTo(12f, 17f); verticalLineTo(21f)
            }
        }
    }

    val Activity: ImageVector by lazy {
        svgIcon("Activity") {
            strokePath {
                moveTo(22f, 12f); horizontalLineTo(18f); lineTo(15f, 21f)
                lineTo(9f, 3f); lineTo(6f, 12f); horizontalLineTo(2f)
            }
        }
    }

    val Flip: ImageVector by lazy {
        svgIcon("Flip") {
            strokePath {
                moveTo(8f, 3f); horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, false, 3f, 5f)
                verticalLineTo(19f); arcTo(2f, 2f, 0f, false, false, 5f, 21f); horizontalLineTo(8f)
                moveTo(16f, 3f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 5f)
                verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 19f, 21f); horizontalLineTo(16f)
                moveTo(12f, 2f); verticalLineTo(5f)
                moveTo(12f, 9f); verticalLineTo(12f)
                moveTo(12f, 16f); verticalLineTo(19f)
            }
        }
    }

    val Clock: ImageVector by lazy {
        svgIcon("Clock") {
            strokePath {
                moveTo(22f, 12f)
                arcTo(10f, 10f, 0f, true, true, 2f, 12f)
                arcTo(10f, 10f, 0f, true, true, 22f, 12f)
                moveTo(12f, 6f); verticalLineTo(12f); lineTo(16f, 14f)
            }
        }
    }

    val Trash: ImageVector by lazy {
        svgIcon("Trash") {
            strokePath {
                moveTo(3f, 6f); horizontalLineTo(21f)
                moveTo(19f, 6f); lineTo(18f, 20f); arcTo(2f, 2f, 0f, false, true, 16f, 22f)
                horizontalLineTo(8f); arcTo(2f, 2f, 0f, false, true, 6f, 20f); lineTo(5f, 6f)
                moveTo(10f, 11f); verticalLineTo(17f)
                moveTo(14f, 11f); verticalLineTo(17f)
                moveTo(9f, 6f); verticalLineTo(4f); arcTo(1f, 1f, 0f, false, true, 10f, 3f)
                horizontalLineTo(14f); arcTo(1f, 1f, 0f, false, true, 15f, 4f); verticalLineTo(6f)
            }
        }
    }

    val Close: ImageVector by lazy {
        svgIcon("Close") {
            strokePath {
                moveTo(18f, 6f); lineTo(6f, 18f)
                moveTo(6f, 6f); lineTo(18f, 18f)
            }
        }
    }

    val Image: ImageVector by lazy {
        svgIcon("Image") {
            strokePath {
                moveTo(5f, 3f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 5f)
                verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 19f, 21f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 19f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 5f, 3f); close()
                moveTo(21f, 15f); lineTo(16f, 10f); lineTo(5f, 21f)
            }
            strokePath {
                moveTo(10f, 8.5f)
                arcTo(1.5f, 1.5f, 0f, true, true, 7f, 8.5f)
                arcTo(1.5f, 1.5f, 0f, true, true, 10f, 8.5f)
            }
        }
    }

    val Plus: ImageVector by lazy {
        svgIcon("Plus") {
            strokePath {
                moveTo(12f, 5f); verticalLineTo(19f)
                moveTo(5f, 12f); horizontalLineTo(19f)
            }
        }
    }

    val Save: ImageVector by lazy {
        svgIcon("Save") {
            strokePath {
                moveTo(19f, 21f); horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 19f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 5f, 3f)
                horizontalLineTo(16f); lineTo(21f, 8f); verticalLineTo(19f)
                arcTo(2f, 2f, 0f, false, true, 19f, 21f); close()
                moveTo(17f, 21f); verticalLineTo(13f); horizontalLineTo(7f); verticalLineTo(21f)
                moveTo(7f, 3f); verticalLineTo(8f); horizontalLineTo(15f)
            }
        }
    }

    val Zap: ImageVector by lazy {
        svgIcon("Zap") {
            strokePath {
                moveTo(13f, 2f); lineTo(3f, 14f); horizontalLineTo(12f)
                lineTo(11f, 22f); lineTo(21f, 10f); horizontalLineTo(12f); close()
            }
        }
    }

    val Sun: ImageVector by lazy {
        svgIcon("Sun") {
            strokePath {
                moveTo(16.5f, 12f)
                arcTo(4.5f, 4.5f, 0f, true, true, 7.5f, 12f)
                arcTo(4.5f, 4.5f, 0f, true, true, 16.5f, 12f)
                moveTo(12f, 2f); verticalLineTo(4f)
                moveTo(12f, 20f); verticalLineTo(22f)
                moveTo(4.93f, 4.93f); lineTo(6.34f, 6.34f)
                moveTo(17.66f, 17.66f); lineTo(19.07f, 19.07f)
                moveTo(2f, 12f); horizontalLineTo(4f)
                moveTo(20f, 12f); horizontalLineTo(22f)
                moveTo(4.93f, 19.07f); lineTo(6.34f, 17.66f)
                moveTo(17.66f, 6.34f); lineTo(19.07f, 4.93f)
            }
        }
    }

    val Moon: ImageVector by lazy {
        svgIcon("Moon") {
            strokePath {
                moveTo(21f, 12.79f)
                arcTo(9f, 9f, 0f, true, true, 11.21f, 3f)
                arcTo(7f, 7f, 0f, false, false, 21f, 12.79f)
                close()
            }
        }
    }

    val ChevronDown: ImageVector by lazy {
        svgIcon("ChevronDown") {
            strokePath {
                moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f)
            }
        }
    }

    val ChevronUp: ImageVector by lazy {
        svgIcon("ChevronUp") {
            strokePath {
                moveTo(18f, 15f); lineTo(12f, 9f); lineTo(6f, 15f)
            }
        }
    }

    val DockTop: ImageVector by lazy {
        svgIcon("DockTop") {
            strokePath {
                moveTo(5f, 3f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 5f)
                verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 19f, 21f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 19f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 5f, 3f); close()
                moveTo(3f, 9f); horizontalLineTo(21f)
            }
        }
    }

    val DockBottom: ImageVector by lazy {
        svgIcon("DockBottom") {
            strokePath {
                moveTo(5f, 3f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 5f)
                verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 19f, 21f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 19f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 5f, 3f); close()
                moveTo(3f, 15f); horizontalLineTo(21f)
            }
        }
    }

    val RotateScreen: ImageVector by lazy {
        svgIcon("RotateScreen") {
            // Horizontal phone body + curved rotation arrow (pure SVG)
            strokePath {
                moveTo(4f, 9f); horizontalLineTo(20f); arcTo(2f, 2f, 0f, false, true, 22f, 11f)
                verticalLineTo(17f); arcTo(2f, 2f, 0f, false, true, 20f, 19f)
                horizontalLineTo(4f); arcTo(2f, 2f, 0f, false, true, 2f, 17f)
                verticalLineTo(11f); arcTo(2f, 2f, 0f, false, true, 4f, 9f); close()
                moveTo(18f, 13f); verticalLineTo(15f)
            }
            strokePath {
                moveTo(7f, 5.5f); arcTo(8.5f, 8.5f, 0f, false, true, 16.5f, 5.5f)
                moveTo(14.2f, 3.2f); lineTo(17f, 5.5f); lineTo(14.4f, 7.6f)
            }
        }
    }

    val ZoomIn: ImageVector by lazy {
        svgIcon("ZoomIn") {
            strokePath {
                moveTo(19f, 11f)
                arcTo(8f, 8f, 0f, true, true, 3f, 11f)
                arcTo(8f, 8f, 0f, true, true, 19f, 11f)
                moveTo(21f, 21f); lineTo(16.65f, 16.65f)
                moveTo(11f, 8f); verticalLineTo(14f)
                moveTo(8f, 11f); horizontalLineTo(14f)
            }
        }
    }

    val Power: ImageVector by lazy {
        svgIcon("Power") {
            strokePath {
                moveTo(12f, 2f); verticalLineTo(12f)
                moveTo(18.36f, 6.64f)
                arcTo(9f, 9f, 0f, true, true, 5.64f, 6.64f)
            }
        }
    }

    val Search: ImageVector by lazy {
        svgIcon("Search") {
            strokePath {
                moveTo(19f, 11f)
                arcTo(8f, 8f, 0f, true, true, 3f, 11f)
                arcTo(8f, 8f, 0f, true, true, 19f, 11f)
                moveTo(21f, 21f); lineTo(16.65f, 16.65f)
            }
        }
    }

    val Calendar: ImageVector by lazy {
        svgIcon("Calendar") {
            strokePath {
                moveTo(5f, 4f); horizontalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 21f, 6f)
                verticalLineTo(20f); arcTo(2f, 2f, 0f, false, true, 19f, 22f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 20f)
                verticalLineTo(6f); arcTo(2f, 2f, 0f, false, true, 5f, 4f); close()
                moveTo(16f, 2f); verticalLineTo(6f)
                moveTo(8f, 2f); verticalLineTo(6f)
                moveTo(3f, 10f); horizontalLineTo(21f)
            }
        }
    }

    val Edit: ImageVector by lazy {
        svgIcon("Edit") {
            strokePath {
                moveTo(17f, 3f)
                arcTo(2.83f, 2.83f, 0f, false, true, 21f, 7f)
                lineTo(7.5f, 20.5f)
                lineTo(2f, 22f)
                lineTo(3.5f, 16.5f)
                close()
            }
        }
    }

    val Share: ImageVector by lazy {
        svgIcon("Share") {
            strokePath {
                moveTo(21f, 5f)
                arcTo(3f, 3f, 0f, true, true, 15f, 5f)
                arcTo(3f, 3f, 0f, true, true, 21f, 5f)
                moveTo(9f, 12f)
                arcTo(3f, 3f, 0f, true, true, 3f, 12f)
                arcTo(3f, 3f, 0f, true, true, 9f, 12f)
                moveTo(21f, 19f)
                arcTo(3f, 3f, 0f, true, true, 15f, 19f)
                arcTo(3f, 3f, 0f, true, true, 21f, 19f)
                moveTo(8.59f, 13.51f); lineTo(15.42f, 17.49f)
                moveTo(15.41f, 6.51f); lineTo(8.59f, 10.49f)
            }
        }
    }

    val Check: ImageVector by lazy {
        svgIcon("Check") {
            strokePath(strokeWidth = 2.2f) {
                moveTo(20f, 6f); lineTo(9f, 17f); lineTo(4f, 12f)
            }
        }
    }

    val CheckSquare: ImageVector by lazy {
        svgIcon("CheckSquare") {
            strokePath {
                moveTo(9f, 11f); lineTo(12f, 14f); lineTo(22f, 4f)
                moveTo(21f, 12f); verticalLineTo(19f); arcTo(2f, 2f, 0f, false, true, 19f, 21f)
                horizontalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 3f, 19f)
                verticalLineTo(5f); arcTo(2f, 2f, 0f, false, true, 5f, 3f)
                horizontalLineTo(16f)
            }
        }
    }

    val MoreVertical: ImageVector by lazy {
        svgIcon("MoreVertical") {
            strokePath(strokeWidth = 2.4f) {
                moveTo(12f, 5f); horizontalLineTo(12.01f)
                moveTo(12f, 12f); horizontalLineTo(12.01f)
                moveTo(12f, 19f); horizontalLineTo(12.01f)
            }
        }
    }

    val ChevronLeft: ImageVector by lazy {
        svgIcon("ChevronLeft") {
            strokePath {
                moveTo(15f, 18f); lineTo(9f, 12f); lineTo(15f, 6f)
            }
        }
    }

    val ChevronRight: ImageVector by lazy {
        svgIcon("ChevronRight") {
            strokePath {
                moveTo(9f, 18f); lineTo(15f, 12f); lineTo(9f, 6f)
            }
        }
    }

    val Info: ImageVector by lazy {
        svgIcon("Info") {
            strokePath {
                moveTo(22f, 12f)
                arcTo(10f, 10f, 0f, true, true, 2f, 12f)
                arcTo(10f, 10f, 0f, true, true, 22f, 12f)
                moveTo(12f, 16f); verticalLineTo(12f)
                moveTo(12f, 8f); horizontalLineTo(12.01f)
            }
        }
    }

    val ArrowUp: ImageVector by lazy {
        svgIcon("ArrowUp") {
            strokePath {
                moveTo(12f, 19f); verticalLineTo(5f)
                moveTo(5f, 12f); lineTo(12f, 5f); lineTo(19f, 12f)
            }
        }
    }

    val Sliders: ImageVector by lazy {
        svgIcon("Sliders") {
            strokePath {
                moveTo(4f, 6f); horizontalLineTo(20f)
                moveTo(4f, 12f); horizontalLineTo(20f)
                moveTo(4f, 18f); horizontalLineTo(20f)
            }
            strokePath(strokeWidth = 2.4f) {
                moveTo(9f, 4f); verticalLineTo(8f)
                moveTo(15f, 10f); verticalLineTo(14f)
                moveTo(11f, 16f); verticalLineTo(20f)
            }
        }
    }

    val Sparkles: ImageVector by lazy {
        svgIcon("Sparkles") {
            strokePath {
                moveTo(12f, 3f)
                lineTo(13.8f, 8.2f)
                lineTo(19f, 10f)
                lineTo(13.8f, 11.8f)
                lineTo(12f, 17f)
                lineTo(10.2f, 11.8f)
                lineTo(5f, 10f)
                lineTo(10.2f, 8.2f)
                close()
                moveTo(18.5f, 15.5f); verticalLineTo(19.5f)
                moveTo(16.5f, 17.5f); horizontalLineTo(20.5f)
                moveTo(5.5f, 15.5f); verticalLineTo(18.5f)
                moveTo(4f, 17f); horizontalLineTo(7f)
            }
        }
    }

    val RotateCcw: ImageVector by lazy {
        svgIcon("RotateCcw") {
            strokePath {
                moveTo(3f, 12f)
                arcTo(9f, 9f, 0f, true, false, 6f, 5.3f)
                lineTo(3f, 8f)
                moveTo(3f, 3f); verticalLineTo(8f); horizontalLineTo(8f)
            }
        }
    }

    val Download: ImageVector by lazy {
        svgIcon("Download") {
            strokePath {
                moveTo(21f, 15f); verticalLineTo(19f)
                arcTo(2f, 2f, 0f, false, true, 19f, 21f)
                horizontalLineTo(5f)
                arcTo(2f, 2f, 0f, false, true, 3f, 19f)
                verticalLineTo(15f)
                moveTo(7f, 10f); lineTo(12f, 15f); lineTo(17f, 10f)
                moveTo(12f, 15f); verticalLineTo(3f)
            }
        }
    }
}
