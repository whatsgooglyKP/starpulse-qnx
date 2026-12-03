package com.starpulse.qnx.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.route.RoutePoint
import com.starpulse.qnx.route.RouteTrail
import com.starpulse.qnx.sensors.VehicleSnapshot
import com.starpulse.qnx.ui.theme.HudColors
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

private val MapBlack = Color(0xFF000000)
private val MapGrid = Color(0xFF161A20)
private val MapBlue = Color(0xFF1A73E8)
private val MapWhite = Color(0xFFFFFFFF)
private val MapMuted = Color(0xFF8A94A6)

/** An outage pin: a real [OutageIncident] with GPS coordinates, numbered oldest-first. */
private data class OutagePin(val number: Int, val lat: Double, val lon: Double)

/**
 * Offline-safe vector route map: no map tiles, no network. Plots the real GPS breadcrumbs
 * from the Pixel 10, outage pins from the black box, and the current heading arrow.
 * Strict black / white / Royal-Cerulean Blue palette, no red.
 */
@Composable
fun RouteTrailCard(
    trail: RouteTrail,
    vehicle: VehicleSnapshot,
    incidents: List<OutageIncident>,
    onClear: () -> Unit,
) {
    val context = LocalContext.current
    val live = vehicle.streaming && vehicle.hasFix && vehicle.latitude != null && vehicle.longitude != null
    val curLat = if (live) vehicle.latitude else null
    val curLon = if (live) vehicle.longitude else null

    // Pins for this trail only (older persisted incidents would zoom the map out to another city).
    val pins = incidents
        .filter { it.latitude != null && it.longitude != null && it.timestampUtcMs >= trail.startedAtMs }
        .sortedBy { it.timestampUtcMs }
        .mapIndexed { i, inc -> OutagePin(i + 1, inc.latitude!!, inc.longitude!!) }

    val hasMapData = trail.points.isNotEmpty() || curLat != null || pins.isNotEmpty()

    // Open-in-Maps target: current fix, else the last trail point, else the latest outage pin.
    val target: Pair<Double, Double>? = when {
        curLat != null && curLon != null -> curLat to curLon
        trail.points.isNotEmpty() -> trail.points.last().let { it.lat to it.lon }
        pins.isNotEmpty() -> pins.last().let { it.lat to it.lon }
        else -> null
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = HudColors.Panel),
        border = BorderStroke(1.dp, HudColors.PanelBorder),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                "LIVE ROUTE & DEAD-ZONE TRAIL",
                color = HudColors.Cyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
            )
            Spacer(Modifier.height(10.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(300.dp)
                    .background(MapBlack, RoundedCornerShape(10.dp))
                    .border(1.dp, MapGrid, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                RouteCanvas(
                    trail = trail,
                    pins = pins,
                    curLat = curLat,
                    curLon = curLon,
                    bearingDeg = if (live) vehicle.bearingDeg else null,
                    showMap = hasMapData,
                )
                if (!hasMapData) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.padding(horizontal = 24.dp),
                    ) {
                        Text(
                            "Acquiring GPS fix…",
                            color = MapWhite,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Live route trail & dead-zone pins plot automatically while driving",
                            color = MapMuted,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            Text(
                String.format(
                    Locale.US,
                    "Distance: %.2f mi · Points: %d · Dead Zones: %d",
                    trail.distanceMiles, trail.points.size, pins.size,
                ),
                color = MapMuted,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { target?.let { openInMaps(context, it.first, it.second) } },
                    enabled = target != null,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MapWhite,
                        contentColor = MapBlack,
                        disabledContainerColor = MapGrid,
                        disabledContentColor = MapMuted,
                    ),
                    modifier = Modifier.weight(1f),
                ) { Text("Open in Maps", fontWeight = FontWeight.Bold) }
                OutlinedButton(
                    onClick = onClear,
                    enabled = trail.points.isNotEmpty() || pins.isNotEmpty(),
                    border = BorderStroke(1.dp, MapBlue),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MapWhite,
                        disabledContentColor = MapMuted,
                    ),
                    modifier = Modifier.weight(1f),
                ) { Text("Clear Trail", fontWeight = FontWeight.Bold) }
            }
        }
    }
}

private fun openInMaps(context: Context, lat: Double, lon: Double) {
    val coords = String.format(Locale.US, "%.6f,%.6f", lat, lon)
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:$coords?q=$coords(StarPulse+QNX)"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No maps app installed: nothing to open, and nothing is faked.
    }
}

@Composable
private fun RouteCanvas(
    trail: RouteTrail,
    pins: List<OutagePin>,
    curLat: Double?,
    curLon: Double?,
    bearingDeg: Float?,
    showMap: Boolean,
) {
    val measurer = rememberTextMeasurer()
    val pinStyle = TextStyle(
        color = MapBlack,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = FontFamily.SansSerif,
    )
    Canvas(Modifier.fillMaxWidth().height(300.dp)) {
        // Subtle grid
        val step = 40.dp.toPx()
        var gx = step
        while (gx < size.width) {
            drawLine(MapGrid, Offset(gx, 0f), Offset(gx, size.height), strokeWidth = 1f)
            gx += step
        }
        var gy = step
        while (gy < size.height) {
            drawLine(MapGrid, Offset(0f, gy), Offset(size.width, gy), strokeWidth = 1f)
            gy += step
        }
        if (!showMap) return@Canvas

        // ---- projection: equirectangular, longitude scaled by cos(lat) so roads keep their shape
        val lats = ArrayList<Double>(trail.points.size + pins.size + 1)
        val lons = ArrayList<Double>(trail.points.size + pins.size + 1)
        trail.points.forEach { lats += it.lat; lons += it.lon }
        pins.forEach { lats += it.lat; lons += it.lon }
        if (curLat != null && curLon != null) { lats += curLat; lons += curLon }
        val minLat = lats.min(); val maxLat = lats.max()
        val minLon = lons.min(); val maxLon = lons.max()
        val midLat = (minLat + maxLat) / 2.0
        val midLon = (minLon + maxLon) / 2.0
        val lonScale = cos(Math.toRadians(midLat))
        // Never zoom closer than ~60 m across, so a parked car is a dot, not a magnified jitter cloud.
        val spanX = max((maxLon - minLon) * lonScale, MIN_SPAN_DEG)
        val spanY = max(maxLat - minLat, MIN_SPAN_DEG)
        val pad = 28.dp.toPx()
        val scale = min((size.width - 2 * pad) / spanX, (size.height - 2 * pad) / spanY).toFloat()
        fun px(lon: Double) = (size.width / 2f + ((lon - midLon) * lonScale * scale).toFloat())
        fun py(lat: Double) = (size.height / 2f - ((lat - midLat) * scale).toFloat())

        // ---- route: blue solid for clear segments, dashed white for obstructed/degraded ones
        val pts = trail.points
        if (pts.size >= 2) {
            val dash = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 7.dp.toPx()))
            var i = 1
            while (i < pts.size) {
                val degraded = pts[i].obstructed
                val path = Path().apply { moveTo(px(pts[i - 1].lon), py(pts[i - 1].lat)) }
                while (i < pts.size && pts[i].obstructed == degraded) {
                    path.lineTo(px(pts[i].lon), py(pts[i].lat))
                    i++
                }
                drawPath(
                    path,
                    color = if (degraded) MapWhite else MapBlue,
                    style = Stroke(
                        width = (if (degraded) 3f else 3.5f).dp.toPx(),
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                        pathEffect = if (degraded) dash else null,
                    ),
                )
            }
        }
        // Start marker
        if (pts.isNotEmpty()) {
            val s = pts.first()
            drawCircle(MapBlack, 6.dp.toPx(), Offset(px(s.lon), py(s.lat)))
            drawCircle(MapBlue, 6.dp.toPx(), Offset(px(s.lon), py(s.lat)), style = Stroke(2.dp.toPx()))
        }

        // ---- outage / dead-zone pins: white disc, blue ring, black number
        pins.forEach { pin ->
            val c = Offset(px(pin.lon), py(pin.lat))
            drawCircle(MapWhite, 10.dp.toPx(), c)
            drawCircle(MapBlue, 10.dp.toPx(), c, style = Stroke(2.5f.dp.toPx()))
            val layout = measurer.measure(pin.number.toString(), pinStyle)
            drawText(layout, topLeft = Offset(c.x - layout.size.width / 2f, c.y - layout.size.height / 2f))
        }

        // ---- current position: white car arrow rotated to the GPS bearing
        val here = when {
            curLat != null && curLon != null -> Offset(px(curLon), py(curLat))
            else -> null
        }
        if (here != null) drawCarArrow(here, bearingDeg)
    }
}

private fun DrawScope.drawCarArrow(at: Offset, bearingDeg: Float?) {
    val r = 13.dp.toPx()
    drawCircle(MapBlack, r + 3.dp.toPx(), at)
    if (bearingDeg == null) {
        // No bearing from the GPS yet (stationary): a plain white position dot, never a guessed heading.
        drawCircle(MapWhite, 6.dp.toPx(), at)
        drawCircle(MapBlue, r, at, style = Stroke(2.dp.toPx()))
        return
    }
    rotate(degrees = bearingDeg, pivot = at) {
        val arrow = Path().apply {
            moveTo(at.x, at.y - r)               // nose
            lineTo(at.x + r * 0.78f, at.y + r * 0.85f)
            lineTo(at.x, at.y + r * 0.40f)       // tail notch
            lineTo(at.x - r * 0.78f, at.y + r * 0.85f)
            close()
        }
        drawPath(arrow, MapWhite)
        drawPath(arrow, MapBlue, style = Stroke(1.5f.dp.toPx(), join = StrokeJoin.Round))
    }
}

private const val MIN_SPAN_DEG = 0.0006
