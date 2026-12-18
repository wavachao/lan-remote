package com.lanremote.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Lightweight Material-style vector icons (zero external icon-pack bloat, works offline).
 */
object AppIcons {
    private fun strokeIcon(
        name: String,
        block: ImageVector.Builder.() -> Unit
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply(block).build()

    private val stroke = SolidColor(Color.Black)

    val Devices: ImageVector by lazy {
        strokeIcon("Devices") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Laptop screen
                moveTo(3f, 6f)
                curveTo(3f, 4.9f, 3.9f, 4f, 5f, 4f)
                horizontalLineTo(17f)
                curveTo(18.1f, 4f, 19f, 4.9f, 19f, 6f)
                verticalLineTo(9f)
                moveTo(3f, 6f)
                verticalLineTo(16f)
                horizontalLineTo(12f)
                moveTo(2f, 19f)
                horizontalLineTo(12f)
                // Phone on right
                moveTo(15f, 10f)
                horizontalLineTo(21f)
                curveTo(21.55f, 10f, 22f, 10.45f, 22f, 11f)
                verticalLineTo(19f)
                curveTo(22f, 19.55f, 21.55f, 20f, 21f, 20f)
                horizontalLineTo(15f)
                curveTo(14.45f, 20f, 14f, 19.55f, 14f, 19f)
                verticalLineTo(11f)
                curveTo(14f, 10.45f, 14.45f, 10f, 15f, 10f)
                close()
                moveTo(17.5f, 17.5f)
                horizontalLineTo(18.5f)
            }
        }
    }

    val Radar: ImageVector by lazy {
        strokeIcon("Radar") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                // Wifi / LAN scan arcs
                moveTo(2.5f, 9.5f)
                curveTo(7.8f, 4.8f, 16.2f, 4.8f, 21.5f, 9.5f)
                moveTo(5.8f, 13f)
                curveTo(9.3f, 9.8f, 14.7f, 9.8f, 18.2f, 13f)
                moveTo(9.2f, 16.4f)
                curveTo(10.8f, 15f, 13.2f, 15f, 14.8f, 16.4f)
                moveTo(12f, 19.5f)
                horizontalLineTo(12.01f)
            }
        }
    }

    val HostCast: ImageVector by lazy {
        strokeIcon("HostCast") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(2f, 8f)
                verticalLineTo(6f)
                curveTo(2f, 4.9f, 2.9f, 4f, 4f, 4f)
                horizontalLineTo(20f)
                curveTo(21.1f, 4f, 22f, 4.9f, 22f, 6f)
                verticalLineTo(18f)
                curveTo(22f, 19.1f, 21.1f, 20f, 20f, 20f)
                horizontalLineTo(14f)
                moveTo(2f, 12f)
                curveTo(6.4f, 12f, 10f, 15.6f, 10f, 20f)
                moveTo(2f, 16f)
                curveTo(4.2f, 16f, 6f, 17.8f, 6f, 20f)
                moveTo(2f, 20f)
                horizontalLineTo(2.01f)
            }
        }
    }

    val Laptop: ImageVector by lazy {
        strokeIcon("Laptop") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 6f)
                curveTo(4f, 4.9f, 4.9f, 4f, 6f, 4f)
                horizontalLineTo(18f)
                curveTo(19.1f, 4f, 20f, 4.9f, 20f, 6f)
                verticalLineTo(16f)
                horizontalLineTo(4f)
                close()
                moveTo(2f, 19f)
                horizontalLineTo(22f)
            }
        }
    }

    val Phone: ImageVector by lazy {
        strokeIcon("Phone") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(7f, 3f)
                horizontalLineTo(17f)
                curveTo(18.1f, 3f, 19f, 3.9f, 19f, 5f)
                verticalLineTo(19f)
                curveTo(19f, 20.1f, 18.1f, 21f, 17f, 21f)
                horizontalLineTo(7f)
                curveTo(5.9f, 21f, 5f, 20.1f, 5f, 19f)
                verticalLineTo(5f)
                curveTo(5f, 3.9f, 5.9f, 3f, 7f, 3f)
                close()
                moveTo(11f, 18f)
                horizontalLineTo(13f)
            }
        }
    }

    val Copy: ImageVector by lazy {
        strokeIcon("Copy") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(9f, 9f)
                horizontalLineTo(19f)
                curveTo(20.1f, 9f, 21f, 9.9f, 21f, 11f)
                verticalLineTo(19f)
                curveTo(21f, 20.1f, 20.1f, 21f, 19f, 21f)
                horizontalLineTo(9f)
                curveTo(7.9f, 21f, 7f, 20.1f, 7f, 19f)
                verticalLineTo(11f)
                curveTo(7f, 9.9f, 7.9f, 9f, 9f, 9f)
                close()
                moveTo(5f, 15f)
                horizontalLineTo(4f)
                curveTo(2.9f, 15f, 2f, 14.1f, 2f, 13f)
                verticalLineTo(5f)
                curveTo(2f, 3.9f, 2.9f, 3f, 4f, 3f)
                horizontalLineTo(14f)
                curveTo(15.1f, 3f, 16f, 3.9f, 16f, 5f)
                verticalLineTo(6f)
            }
        }
    }

    val Pin: ImageVector by lazy {
        strokeIcon("Pin") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 17f)
                verticalLineTo(22f)
                moveTo(5f, 17f)
                horizontalLineTo(19f)
                lineTo(17f, 11f)
                verticalLineTo(5f)
                horizontalLineTo(18f)
                verticalLineTo(3f)
                horizontalLineTo(6f)
                verticalLineTo(5f)
                horizontalLineTo(7f)
                verticalLineTo(11f)
                close()
            }
        }
    }

    val Keyboard: ImageVector by lazy {
        strokeIcon("Keyboard") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(3f, 6f)
                horizontalLineTo(21f)
                curveTo(21.55f, 6f, 22f, 6.45f, 22f, 7f)
                verticalLineTo(17f)
                curveTo(22f, 17.55f, 21.55f, 18f, 21f, 18f)
                horizontalLineTo(3f)
                curveTo(2.45f, 18f, 2f, 17.55f, 2f, 17f)
                verticalLineTo(7f)
                curveTo(2f, 6.45f, 2.45f, 6f, 3f, 6f)
                close()
                moveTo(6f, 10f)
                horizontalLineTo(6.01f)
                moveTo(10f, 10f)
                horizontalLineTo(10.01f)
                moveTo(14f, 10f)
                horizontalLineTo(14.01f)
                moveTo(18f, 10f)
                horizontalLineTo(18.01f)
                moveTo(8f, 14f)
                horizontalLineTo(16f)
            }
        }
    }

    val Rotate: ImageVector by lazy {
        strokeIcon("Rotate") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(20f, 12f)
                arcTo(8f, 8f, 0f, isMoreThanHalf = true, isPositiveArc = true, 12f, 4f)
                curveTo(14.8f, 4f, 17.3f, 5.4f, 18.8f, 7.6f)
                moveTo(20f, 4f)
                verticalLineTo(8f)
                horizontalLineTo(16f)
            }
        }
    }

    val VolumeOn: ImageVector by lazy {
        strokeIcon("VolumeOn") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(11f, 5f)
                lineTo(6f, 9f)
                horizontalLineTo(2f)
                verticalLineTo(15f)
                horizontalLineTo(6f)
                lineTo(11f, 19f)
                close()
                moveTo(15.5f, 8.5f)
                curveTo(16.9f, 9.9f, 16.9f, 14.1f, 15.5f, 15.5f)
                moveTo(18.5f, 5.5f)
                curveTo(21.5f, 8.5f, 21.5f, 15.5f, 18.5f, 18.5f)
            }
        }
    }

    val VolumeOff: ImageVector by lazy {
        strokeIcon("VolumeOff") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(11f, 5f)
                lineTo(6f, 9f)
                horizontalLineTo(2f)
                verticalLineTo(15f)
                horizontalLineTo(6f)
                lineTo(11f, 19f)
                close()
                moveTo(22f, 9f)
                lineTo(16f, 15f)
                moveTo(16f, 9f)
                lineTo(22f, 15f)
            }
        }
    }

    val Touch: ImageVector by lazy {
        strokeIcon("Touch") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 11f)
                verticalLineTo(21f)
                moveTo(9f, 14f)
                lineTo(12f, 11f)
                lineTo(15f, 14f)
                moveTo(7f, 11f)
                arcTo(5f, 5f, 0f, isMoreThanHalf = true, isPositiveArc = true, 17f, 11f)
            }
        }
    }

    val Folder: ImageVector by lazy {
        strokeIcon("Folder") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(3f, 6f)
                curveTo(3f, 4.9f, 3.9f, 4f, 5f, 4f)
                horizontalLineTo(10f)
                lineTo(12f, 6f)
                horizontalLineTo(19f)
                curveTo(20.1f, 6f, 21f, 6.9f, 21f, 8f)
                verticalLineTo(18f)
                curveTo(21f, 19.1f, 20.1f, 20f, 19f, 20f)
                horizontalLineTo(5f)
                curveTo(3.9f, 20f, 3f, 19.1f, 3f, 18f)
                close()
            }
        }
    }

    val PowerOff: ImageVector by lazy {
        strokeIcon("PowerOff") {
            path(
                stroke = stroke,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(12f, 2f)
                verticalLineTo(11f)
                moveTo(18.36f, 6.64f)
                arcTo(9f, 9f, 0f, isMoreThanHalf = true, isPositiveArc = true, 5.64f, 6.64f)
            }
        }
    }

    val Sliders: ImageVector by lazy {
        strokeIcon("Sliders") {
            path(
                stroke = stroke,
                strokeLineWidth = 2f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(4f, 7f)
                horizontalLineTo(20f)
                moveTo(4f, 12f)
                horizontalLineTo(20f)
                moveTo(4f, 17f)
                horizontalLineTo(20f)
            }
        }
    }

    val Lock: ImageVector by lazy {
        strokeIcon("Lock") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(5f, 11f)
                horizontalLineTo(19f)
                curveTo(19.55f, 11f, 20f, 11.45f, 20f, 12f)
                verticalLineTo(20f)
                curveTo(20f, 20.55f, 19.55f, 21f, 19f, 21f)
                horizontalLineTo(5f)
                curveTo(4.45f, 21f, 4f, 20.55f, 4f, 20f)
                verticalLineTo(12f)
                curveTo(4f, 11.45f, 4.45f, 11f, 5f, 11f)
                close()
                moveTo(8f, 11f)
                verticalLineTo(7f)
                arcTo(4f, 4f, 0f, isMoreThanHalf = false, isPositiveArc = true, 16f, 7f)
                verticalLineTo(11f)
            }
        }
    }

    val MousePointer: ImageVector by lazy {
        strokeIcon("MousePointer") {
            path(
                stroke = stroke,
                strokeLineWidth = 1.9f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round
            ) {
                moveTo(5f, 3f)
                lineTo(19f, 10.5f)
                lineTo(12.2f, 12.6f)
                lineTo(9.8f, 19.5f)
                close()
                moveTo(13f, 13f)
                lineTo(18.5f, 18.5f)
            }
        }
    }
}
