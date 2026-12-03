package com.starpulse.qnx.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import com.starpulse.qnx.ui.theme.HudColors
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 12-wedge sky obstruction radar. North is up; wedge i spans [i*30, i*30+30) degrees clockwise
 * from north and is shaded by the dish's real `wedge_fraction_obstructed[i]`.
 * With no live data it draws an empty ring and "Awaiting live dish" – never placeholder values.
 */
@Composable
fun SkyObstructionRadar(
    wedges: List<Float>?,
    live: Boolean,
    boresightAzimuthDeg: Float?,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val labelStyle = TextStyle(color = HudColors.TextMuted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    val pctStyle = TextStyle(color = HudColors.TextPrimary, fontSize = 10.sp)
    val awaitStyle = TextStyle(color = HudColors.Amber, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)

    Canvas(modifier = modifier.fillMaxWidth().aspectRatio(1f)) {
        val labelPad = 22.sp.toPx()
        val radius = min(size.width, size.height) / 2f - labelPad
        val c = Offset(size.width / 2f, size.height / 2f)
        val arcTopLeft = Offset(c.x - radius, c.y - radius)
        val arcSize = Size(radius * 2, radius * 2)
        val showData = live && wedges != null && wedges.size == 12

        // Wedges (Compose angles: 0 = east, clockwise; compass azimuth a -> a - 90).
        if (showData) {
            wedges!!.forEachIndexed { i, f ->
                val frac = f.coerceIn(0f, 1f)
                val color = when {
                    frac >= 0.5f -> HudColors.Red
                    frac >= 0.15f -> HudColors.Amber
                    else -> HudColors.Green
                }
                drawArc(
                    color = color.copy(alpha = 0.12f + 0.78f * frac),
                    startAngle = i * 30f - 90f,
                    sweepAngle = 30f,
                    useCenter = true,
                    topLeft = arcTopLeft,
                    size = arcSize,
                )
            }
        }

        // Range rings + wedge spokes.
        for (k in 1..3) {
            drawCircle(HudColors.PanelBorder, radius * k / 3f, c, style = Stroke(width = 1.5f))
        }
        drawCircle(HudColors.Cyan.copy(alpha = 0.6f), radius, c, style = Stroke(width = 2.5f))
        for (i in 0 until 12) {
            val a = Math.toRadians((i * 30.0) - 90.0)
            drawLine(
                HudColors.PanelBorder,
                c,
                Offset(c.x + radius * cos(a).toFloat(), c.y + radius * sin(a).toFloat()),
                strokeWidth = 1.2f,
            )
        }

        // Cardinal labels.
        listOf("N" to 0.0, "E" to 90.0, "S" to 180.0, "W" to 270.0).forEach { (label, az) ->
            val a = Math.toRadians(az - 90.0)
            val layout = measurer.measure(label, labelStyle)
            val r = radius + labelPad / 2f
            drawText(
                layout,
                topLeft = Offset(
                    c.x + r * cos(a).toFloat() - layout.size.width / 2f,
                    c.y + r * sin(a).toFloat() - layout.size.height / 2f,
                ),
            )
        }

        if (showData) {
            // Per-wedge percentage at 70% radius.
            wedges!!.forEachIndexed { i, f ->
                if (f >= 0.01f) {
                    val a = Math.toRadians(i * 30.0 + 15.0 - 90.0)
                    val layout = measurer.measure("${(f * 100).toInt()}%", pctStyle)
                    drawText(
                        layout,
                        topLeft = Offset(
                            c.x + radius * 0.7f * cos(a).toFloat() - layout.size.width / 2f,
                            c.y + radius * 0.7f * sin(a).toFloat() - layout.size.height / 2f,
                        ),
                    )
                }
            }
            // Dish boresight azimuth marker.
            boresightAzimuthDeg?.let { az ->
                val a = Math.toRadians(az.toDouble() - 90.0)
                drawLine(
                    HudColors.Cyan,
                    c,
                    Offset(c.x + radius * cos(a).toFloat(), c.y + radius * sin(a).toFloat()),
                    strokeWidth = 3f,
                )
            }
            drawCircle(HudColors.Cyan, 4f, c)
        } else {
            val layout = measurer.measure("Awaiting live dish", awaitStyle)
            drawText(layout, topLeft = Offset(c.x - layout.size.width / 2f, c.y - layout.size.height / 2f))
        }
    }
}
