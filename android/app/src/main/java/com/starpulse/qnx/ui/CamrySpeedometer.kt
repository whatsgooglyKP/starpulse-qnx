package com.starpulse.qnx.ui

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.starpulse.qnx.sensors.VehicleSnapshot
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Classic 2005 Toyota Camry 0–140 MPH cluster gauge, rendered in strict monochrome
 * (pure black face, pure white ticks/needle, muted silver-gray inner km/h ring).
 * Zero red and zero color accents inside the dial. Needle angle is derived only from
 * a real `speedMps` (GPS + IMU fusion); `null` parks the needle at 0 and shows "— MPH".
 */
@Composable
fun CamrySpeedometer(
    speedMps: Float?,
    bearingDeg: Float?,
    modifier: Modifier = Modifier,
) {
    val measurer = rememberTextMeasurer()
    val speedMph = speedMps?.let { it * VehicleSnapshot.MPS_TO_MPH }
    val animatedMph by animateFloatAsState(
        targetValue = speedMph?.coerceIn(0f, MAX_MPH) ?: 0f,
        animationSpec = tween(durationMillis = 85, easing = LinearOutSlowInEasing),
        label = "camryNeedle",
    )

    val majorStyle = TextStyle(
        color = Color.White,
        fontSize = 22.sp,
        fontWeight = FontWeight.Bold,
        fontStyle = FontStyle.Italic,
        fontFamily = FontFamily.SansSerif,
    )
    val kmhStyle = TextStyle(
        color = KMH_GRAY,
        fontSize = 9.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
    )
    val mphLabelStyle = TextStyle(
        color = Color.White,
        fontSize = 16.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.SansSerif,
        letterSpacing = 1.2.sp,
    )
    val kmhLabelStyle = TextStyle(
        color = KMH_GRAY,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.SansSerif,
    )
    val lcdStyle = TextStyle(
        color = Color.White,
        fontSize = 16.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
    )
    val captionStyle = TextStyle(
        color = Color(0xFF9A9A9A),
        fontSize = 9.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
        letterSpacing = 0.6.sp,
    )
    val headingStyle = TextStyle(
        color = Color.White,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.Monospace,
    )

    Canvas(modifier = modifier.fillMaxWidth().aspectRatio(1f)) {
        val c = Offset(size.width / 2f, size.height / 2f)
        val outer = min(size.width, size.height) / 2f
        val bezelWidth = 7.dp.toPx()
        val faceR = outer - bezelWidth - 2.dp.toPx()

        // Subtle neutral-gray outer bezel, pure black dial face.
        drawCircle(BEZEL_GRAY, outer, c, style = Stroke(width = bezelWidth))
        drawCircle(Color.Black, faceR, c)
        drawCircle(BEZEL_INNER, faceR, c, style = Stroke(width = 1.5.dp.toPx()))

        val tickOuter = faceR * 0.96f
        val majorInner = faceR * 0.84f
        val mediumInner = faceR * 0.88f
        val fineInner = faceR * 0.915f
        val mphNumR = faceR * 0.72f
        val kmhTickOuter = faceR * 0.64f
        val kmhTickInner = faceR * 0.60f
        val kmhNumR = faceR * 0.52f

        // MPH ticks every 5 mph: fine / medium (10s) / major (20s).
        var mphTick = 0
        while (mphTick <= MAX_MPH.toInt()) {
            val angle = mphToCanvasAngle(mphTick.toFloat())
            val isMajor = mphTick % 20 == 0
            val isMedium = mphTick % 10 == 0
            val inner = when {
                isMajor -> majorInner
                isMedium -> mediumInner
                else -> fineInner
            }
            val stroke = when {
                isMajor -> 3.2.dp.toPx()
                isMedium -> 2.2.dp.toPx()
                else -> 1.15.dp.toPx()
            }
            drawLine(
                Color.White,
                polar(c, inner, angle),
                polar(c, tickOuter, angle),
                strokeWidth = stroke,
                cap = StrokeCap.Butt,
            )
            mphTick += 5
        }

        // Bold white MPH numerals just inside the major ticks.
        listOf(0, 20, 40, 60, 80, 100, 120, 140).forEach { value ->
            val layout = measurer.measure("$value", majorStyle)
            val p = polar(c, mphNumR, mphToCanvasAngle(value.toFloat()))
            drawText(
                layout,
                topLeft = Offset(p.x - layout.size.width / 2f, p.y - layout.size.height / 2f),
            )
        }

        // Subtle inner km/h scale at the exact matching mph angle (km/h / 1.609344).
        var kmh = 0
        while (kmh <= 220) {
            val angle = mphToCanvasAngle(kmh / KMH_PER_MPH)
            drawLine(
                KMH_GRAY,
                polar(c, kmhTickInner, angle),
                polar(c, kmhTickOuter, angle),
                strokeWidth = if (kmh % 20 == 0) 1.6.dp.toPx() else 1.0.dp.toPx(),
                cap = StrokeCap.Butt,
            )
            if (kmh % 20 == 0) {
                val layout = measurer.measure("$kmh", kmhStyle)
                val p = polar(c, kmhNumR, angle)
                drawText(
                    layout,
                    topLeft = Offset(p.x - layout.size.width / 2f, p.y - layout.size.height / 2f),
                )
            }
            kmh += 20
        }

        // "MPH" just below the 60 / 80 numerals, with muted "km/h" beneath it.
        val mphLabel = measurer.measure("MPH", mphLabelStyle)
        val kmhLabel = measurer.measure("km/h", kmhLabelStyle)
        val labelAnchor = polar(c, faceR * 0.34f, 270f)
        drawText(
            mphLabel,
            topLeft = Offset(
                labelAnchor.x - mphLabel.size.width / 2f,
                labelAnchor.y - mphLabel.size.height,
            ),
        )
        drawText(
            kmhLabel,
            topLeft = Offset(
                labelAnchor.x - kmhLabel.size.width / 2f,
                labelAnchor.y + 2.dp.toPx(),
            ),
        )

        // Bottom odometer-style monochrome LCD.
        val lcdW = faceR * 0.92f
        val lcdH = 28.dp.toPx()
        val lcdTopLeft = Offset(c.x - lcdW / 2f, c.y + faceR * 0.42f)
        drawRoundRect(
            color = LCD_FILL,
            topLeft = lcdTopLeft,
            size = Size(lcdW, lcdH),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
        )
        drawRoundRect(
            color = LCD_BORDER,
            topLeft = lcdTopLeft,
            size = Size(lcdW, lcdH),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
            style = Stroke(width = 1.dp.toPx()),
        )
        val lcdText = if (speedMph != null) {
            String.format(java.util.Locale.US, "%.1f MPH", speedMph)
        } else {
            "— MPH"
        }
        val lcdLayout = measurer.measure(lcdText, lcdStyle)
        drawText(
            lcdLayout,
            topLeft = Offset(
                c.x - lcdLayout.size.width / 2f,
                lcdTopLeft.y + (lcdH - lcdLayout.size.height) / 2f,
            ),
        )

        var captionY = lcdTopLeft.y + lcdH + 6.dp.toPx()
        if (speedMps == null) {
            val cap = measurer.measure("ACQUIRING GPS FIX", captionStyle)
            drawText(cap, topLeft = Offset(c.x - cap.size.width / 2f, captionY))
            captionY += cap.size.height + 2.dp.toPx()
        }
        if (bearingDeg != null) {
            val heading = measurer.measure(compassLabel(bearingDeg), headingStyle)
            drawText(heading, topLeft = Offset(c.x - heading.size.width / 2f, captionY))
        }

        // Pure-white tapered needle with a soft white glow, parked at 0 until a real speed arrives.
        val needleAngle = mphToCanvasAngle(animatedMph)
        val tip = polar(c, faceR * 0.82f, needleAngle)
        val tail = polar(c, faceR * 0.14f, needleAngle + 180f)
        val perp = needleAngle + 90f
        val hubHalf = 5.dp.toPx()
        val tailHalf = 3.6.dp.toPx()
        val needle = Path().apply {
            moveTo(tip.x, tip.y)
            lineTo(c.x + hubHalf * cosDeg(perp), c.y + hubHalf * sinDeg(perp))
            lineTo(tail.x + tailHalf * cosDeg(perp), tail.y + tailHalf * sinDeg(perp))
            lineTo(tail.x - tailHalf * cosDeg(perp), tail.y - tailHalf * sinDeg(perp))
            lineTo(c.x - hubHalf * cosDeg(perp), c.y - hubHalf * sinDeg(perp))
            close()
        }
        // Soft white glow (layered translucent strokes — no colored bloom).
        for (i in 3 downTo 1) {
            drawPath(
                needle,
                Color.White.copy(alpha = 0.07f * i),
                style = Stroke(width = 5.dp.toPx() * i, cap = StrokeCap.Round),
            )
        }
        drawPath(needle, Color.White)

        // Pure black center hub with a crisp thin white ring.
        drawCircle(Color.Black, 11.dp.toPx(), c)
        drawCircle(Color.White, 11.dp.toPx(), c, style = Stroke(width = 1.6.dp.toPx()))
        drawCircle(Color.Black, 6.dp.toPx(), c)
        drawCircle(Color.White, 6.dp.toPx(), c, style = Stroke(width = 1.1.dp.toPx()))
    }
}

private val BEZEL_GRAY = Color(0xFF3A3A3A)
private val BEZEL_INNER = Color(0xFF4A4A4A)
private val KMH_GRAY = Color(0xFF6E747E)
private val LCD_FILL = Color(0xFF0E0E0E)
private val LCD_BORDER = Color(0xFF3A3A3A)

private const val MAX_MPH = 140f
/** Camry layout: 0 MPH at lower-left 168°, clockwise 210° sweep to 140 MPH at 18°. */
private const val ARC_START_DEG = 168f
private const val ARC_SWEEP_DEG = 210f
private const val KMH_PER_MPH = 1.609344f

private val CARDINAL = arrayOf(
    "N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE",
    "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW",
)

internal fun mphToCanvasAngle(mph: Float): Float =
    ARC_START_DEG + (mph.coerceIn(0f, MAX_MPH) / MAX_MPH) * ARC_SWEEP_DEG

internal fun compassLabel(bearingDeg: Float): String {
    val wrapped = ((bearingDeg % 360f) + 360f) % 360f
    val idx = ((wrapped / 22.5f) + 0.5f).toInt() % 16
    return "${CARDINAL[idx]} · ${wrapped.roundToInt()}°"
}

private fun polar(c: Offset, r: Float, angleDeg: Float): Offset =
    Offset(c.x + r * cosDeg(angleDeg), c.y + r * sinDeg(angleDeg))

private fun cosDeg(deg: Float): Float = cos(Math.toRadians(deg.toDouble())).toFloat()

private fun sinDeg(deg: Float): Float = sin(Math.toRadians(deg.toDouble())).toFloat()
