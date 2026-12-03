package com.starpulse.qnx.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.starpulse.qnx.StarPulseViewModel
import com.starpulse.qnx.ai.GeminiNanoClient
import com.starpulse.qnx.ai.HybridOutageEngine
import com.starpulse.qnx.ai.InferenceRoute
import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.ai.UsageMetrics
import com.starpulse.qnx.data.SettingsStore
import com.starpulse.qnx.data.StarPulseSettings
import com.starpulse.qnx.network.QnxStarlinkClient
import com.starpulse.qnx.network.StarlinkSnapshot
import com.starpulse.qnx.sensors.VehicleSnapshot
import com.starpulse.qnx.sensors.VehicleTelemetryStreamer
import com.starpulse.qnx.ui.theme.HudColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val DASH = "—"

@Composable
fun StarPulseScreen(vm: StarPulseViewModel) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val streaming by vm.streaming.collectAsStateWithLifecycle()
    val vehicle by vm.vehicleStreamer.snapshot.collectAsStateWithLifecycle()
    val starlink by vm.starlinkClient.snapshot.collectAsStateWithLifecycle()
    val incidents by vm.engine.incidents.collectAsStateWithLifecycle()
    val route by vm.route.collectAsStateWithLifecycle()
    val metrics by vm.engine.metrics.collectAsStateWithLifecycle()
    val online by vm.engine.online.collectAsStateWithLifecycle()
    val outageActive by vm.engine.outageActive.collectAsStateWithLifecycle()
    val nanoAvailability by vm.engine.nano.availability.collectAsStateWithLifecycle()
    val nanoDetail by vm.engine.nano.detail.collectAsStateWithLifecycle()
    val routeLog by vm.engine.lastRouteLog.collectAsStateWithLifecycle()

    var permissionMessage by remember { mutableStateOf<String?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.any { it }) {
            permissionMessage = if (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true) null
            else "Approximate location only: enable Precise location for real GPS speed/heading."
            vm.startStreaming()
        } else {
            permissionMessage = "Location denied: GPS speed/position stay blank. IMU + QNX polling still run."
            vm.startStreaming()
        }
    }

    // Keep the HUD awake while streaming on the dash mount.
    val view = LocalView.current
    DisposableEffect(streaming) {
        view.keepScreenOn = streaming
        onDispose { view.keepScreenOn = false }
    }

    val onToggle: () -> Unit = {
        if (streaming) {
            vm.stopStreaming()
        } else if (vm.vehicleStreamer.hasLocationPermission()) {
            vm.startStreaming()
        } else {
            permissionLauncher.launch(
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            )
        }
    }

    val starlinkLive = streaming && starlink.connected
    val cloudReady = online && settings.cloudApiKey.isNotBlank()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(HudColors.Background)
            .safeDrawingPadding(),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Header(
                starlinkLive = starlinkLive,
                bridgeReachable = streaming && starlink.bridgeReachable,
                vehicleStreaming = streaming && vehicle.udpTarget != null && vehicle.lastSendError == null,
                gpsFix = vehicle.hasFix,
                cloudReady = cloudReady,
                online = online,
                outageActive = outageActive,
            )
        }
        item {
            SettingsBar(
                settings = settings,
                streaming = streaming,
                permissionMessage = permissionMessage,
                onSave = vm::saveSettings,
                onToggle = onToggle,
            )
        }
        item { TelemetryCard(streaming, starlink, vehicle) }
        item { RadarCard(starlink, starlinkLive) }
        item { SpeedometerCard(vehicle) }
        item { RouteTrailCard(trail = route, vehicle = vehicle, incidents = incidents, onClear = vm::clearRoute) }
        item { VehicleCard(streaming, vehicle) }
        item {
            AiRoutingCard(
                metrics = metrics,
                online = online,
                cloudKeySet = settings.cloudApiKey.isNotBlank(),
                nanoAvailability = nanoAvailability,
                nanoDetail = nanoDetail,
                routeLog = routeLog,
                incidentCount = incidents.size,
                incidentsPath = vm.engine.incidentsFilePath(),
            )
        }
        if (incidents.isEmpty()) {
            item {
                Text(
                    "No outages logged yet. The black box fires automatically on a real Starlink " +
                        "link loss, obstruction, ≥25% ping drop or ≥150 ms latency.",
                    color = HudColors.TextMuted,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        } else {
            items(incidents, key = { it.id + it.timestampUtcMs }) { IncidentRow(it) }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

// ---------------------------------------------------------------- header

@Composable
private fun Header(
    starlinkLive: Boolean,
    bridgeReachable: Boolean,
    vehicleStreaming: Boolean,
    gpsFix: Boolean,
    cloudReady: Boolean,
    online: Boolean,
    outageActive: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "StarPulse QNX",
            color = HudColors.Cyan,
            fontSize = 26.sp,
            fontWeight = FontWeight.Black,
        )
        Text(
            "Outage & Road-Event Black Box",
            color = HudColors.TextPrimary,
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        StatusPill(
            label = "QNX /dev/starlink",
            value = when {
                starlinkLive -> "LIVE"
                bridgeReachable -> "bridge up · dish offline"
                else -> "awaiting"
            },
            color = when {
                starlinkLive -> HudColors.Green
                bridgeReachable -> HudColors.Amber
                else -> HudColors.TextMuted
            },
        )
        StatusPill(
            label = "Pixel 10 GPS/IMU → /dev/vehicle",
            value = when {
                vehicleStreaming && gpsFix -> "streaming 10 Hz"
                vehicleStreaming -> "streaming · acquiring GPS"
                else -> "idle"
            },
            color = if (vehicleStreaming) HudColors.Green else HudColors.TextMuted,
        )
        StatusPill(
            label = "AI Route",
            value = if (cloudReady) "Cloud Online" else if (online) "Gemini Nano (no cloud key)" else "Gemini Nano Offline",
            color = if (cloudReady) HudColors.Violet else HudColors.Cyan,
        )
        if (outageActive) {
            StatusPill(label = "OUTAGE", value = "black box recording", color = HudColors.Red)
        }
    }
}

@Composable
private fun StatusPill(label: String, value: String, color: Color) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .border(1.dp, color.copy(alpha = 0.55f), RoundedCornerShape(50))
            .background(color.copy(alpha = 0.08f), RoundedCornerShape(50))
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(label, color = HudColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(8.dp))
        Text(value, color = color, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ---------------------------------------------------------------- settings

@Composable
private fun SettingsBar(
    settings: StarPulseSettings,
    streaming: Boolean,
    permissionMessage: String?,
    onSave: (String, String) -> Unit,
    onToggle: () -> Unit,
) {
    var host by rememberSaveable { mutableStateOf(settings.qnxHost) }
    var key by rememberSaveable { mutableStateOf(settings.cloudApiKey) }
    LaunchedEffect(settings) {
        if (host.isEmpty()) host = settings.qnxHost
        if (key.isEmpty()) key = settings.cloudApiKey
    }
    val dirty = host.trim() != settings.qnxHost || key.trim() != settings.cloudApiKey

    HudCard(title = "Target & Settings") {
        OutlinedTextField(
            value = host,
            onValueChange = { host = it },
            label = { Text("QNX bridge host IP") },
            placeholder = { Text(SettingsStore.DEFAULT_HOST_HINT) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = key,
            onValueChange = { key = it },
            label = { Text("Cloud API key (optional: OpenAI sk-… or Gemini)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            "UDP → :${VehicleTelemetryStreamer.VEHICLE_UDP_PORT} (/dev/vehicle) · " +
                "HTTP ← :${QnxStarlinkClient.STARLINK_HTTP_PORT}/starlink (/dev/starlink)",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (!settings.hasUsableHost) {
            Text(
                "Enter the LAN IP of the machine running the QNX bridge to stream to QNX. " +
                    "Until then sensors run locally only.",
                color = HudColors.Amber,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        permissionMessage?.let {
            Text(it, color = HudColors.Amber, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedButton(
                onClick = { onSave(host, key) },
                enabled = dirty,
                border = BorderStroke(1.dp, if (dirty) HudColors.Cyan else HudColors.PanelBorder),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = Color.White,
                    disabledContentColor = Color(0xFF8A94A6),
                ),
                modifier = Modifier.weight(1f),
            ) { Text("Save", fontWeight = FontWeight.Bold) }
            Button(
                onClick = onToggle,
                border = if (streaming) BorderStroke(1.5.dp, Color.White) else null,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (streaming) Color.Black else HudColors.Cyan,
                    contentColor = Color.White,
                ),
                modifier = Modifier.weight(1.4f),
            ) {
                Text(
                    if (streaming) "Stop Live Streaming" else "Start Live Streaming",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
    }
}

// ---------------------------------------------------------------- telemetry

@Composable
private fun TelemetryCard(streaming: Boolean, s: StarlinkSnapshot, v: VehicleSnapshot) {
    val live = streaming && s.connected
    HudCard(title = "Live Telemetry") {
        if (!live) {
            Text(
                StarlinkSnapshot.STATUS_AWAITING,
                color = HudColors.Amber,
                fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp,
            )
            val detail = when {
                !streaming -> "Streaming is stopped."
                s.bridgeReachable -> "Bridge status: ${s.status}"
                s.lastError != null -> "Bridge: ${s.lastError}"
                else -> s.status
            }
            Text(detail, color = HudColors.TextMuted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(8.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile("Ping", if (live) fmt(s.popPingLatencyMs, "%.0f") else DASH, "ms", Modifier.weight(1f),
                alert = live && (s.popPingLatencyMs ?: 0f) >= HybridOutageEngine.LATENCY_THRESHOLD_MS)
            MetricTile("Drop", if (live) fmt(s.popPingDropRate?.times(100f), "%.1f") else DASH, "%", Modifier.weight(1f),
                alert = live && (s.popPingDropRate ?: 0f) >= HybridOutageEngine.DROP_THRESHOLD)
            MetricTile("Obstructed", if (live) fmt(s.fractionObstructed?.times(100f), "%.1f") else DASH, "%", Modifier.weight(1f),
                alert = live && s.currentlyObstructed == true)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile("Downlink", if (live) fmt(s.downlinkMbps, "%.1f") else DASH, "Mbps", Modifier.weight(1f))
            MetricTile("Uplink", if (live) fmt(s.uplinkMbps, "%.1f") else DASH, "Mbps", Modifier.weight(1f))
            MetricTile("QNX poll", if (live) s.pollLatencyUs?.toString() ?: DASH else DASH, "µs", Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile(
                "Speed",
                if (streaming && v.hasFix) fmt(v.speedMph, "%.1f") else DASH,
                if (streaming && !v.hasFix) "Acquiring GPS fix…" else "mph",
                Modifier.weight(1f),
            )
            MetricTile("G-Force", if (streaming) fmt(v.gForce, "%.2f") else DASH, "g", Modifier.weight(1f))
            MetricTile("Bridge RTT", if (streaming && s.bridgeReachable) s.httpRoundTripMs?.toString() ?: DASH else DASH,
                "ms", Modifier.weight(1f))
        }
        if (live) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Dish ${s.deviceId ?: DASH} · fw ${s.softwareVersion ?: DASH} · up ${s.uptimeS?.let { "${it / 3600}h" } ?: DASH}" +
                    " · SNR ok ${s.isSnrAboveNoiseFloor?.toString() ?: DASH} · status ${s.status}",
                color = HudColors.TextMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun MetricTile(label: String, value: String, unit: String, modifier: Modifier = Modifier, alert: Boolean = false) {
    Column(
        modifier = modifier
            .background(Color(0xFF0F1924), RoundedCornerShape(10.dp))
            .border(1.dp, if (alert) HudColors.Red else HudColors.PanelBorder, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        Text(label.uppercase(), color = HudColors.TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(
            value,
            color = if (alert) HudColors.Red else HudColors.TextPrimary,
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Text(unit, color = HudColors.TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ---------------------------------------------------------------- radar

@Composable
private fun RadarCard(s: StarlinkSnapshot, live: Boolean) {
    HudCard(title = "12-Wedge Sky Obstruction Radar") {
        SkyObstructionRadar(
            wedges = s.wedgeFractionObstructed,
            live = live,
            boresightAzimuthDeg = s.boresightAzimuthDeg,
            modifier = Modifier.padding(horizontal = 24.dp),
        )
        val caption = if (live) {
            "Boresight az ${fmt(s.boresightAzimuthDeg, "%.1f")}° · el ${fmt(s.boresightElevationDeg, "%.1f")}° · " +
                "obstruction window ${fmt(s.validS, "%.0f")} s" +
                if (s.wedgeFractionObstructed == null) " · dish has not reported wedge data yet" else ""
        } else {
            "Radar fills from the dish's real wedge_fraction_obstructed once /dev/starlink is live."
        }
        Text(caption, color = HudColors.TextMuted, fontSize = 12.sp)
    }
}

// ---------------------------------------------------------------- speedometer

@Composable
private fun SpeedometerCard(v: VehicleSnapshot) {
    HudCard(title = "Vehicle Speedometer") {
        CamrySpeedometer(
            speedMps = v.speedMps,
            bearingDeg = v.bearingDeg,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
    }
}

// ---------------------------------------------------------------- vehicle

@Composable
private fun VehicleCard(streaming: Boolean, v: VehicleSnapshot) {
    HudCard(title = "Pixel 10 GPS / IMU → /dev/vehicle") {
        if (!streaming) {
            Text("Streaming stopped.", color = HudColors.TextMuted, fontSize = 13.sp)
            return@HudCard
        }
        if (!v.hasFix) {
            Text("Acquiring GPS fix…", color = HudColors.Amber, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
        MonoLine("Position", if (v.hasFix) "${fmt(v.latitude, "%.6f")}, ${fmt(v.longitude, "%.6f")}" else DASH)
        MonoLine("Accuracy / provider", if (v.hasFix) "± ${fmt(v.accuracyM, "%.1f")} m · ${v.locationProvider ?: DASH}" else DASH)
        MonoLine("Speed", if (v.hasFix) "${fmt(v.speedMps, "%.2f")} m/s · ${fmt(v.speedMph, "%.1f")} mph" else DASH)
        MonoLine("Bearing / altitude", if (v.hasFix) "${fmt(v.bearingDeg, "%.0f")}° · ${fmt(v.altitudeM, "%.0f")} m" else DASH)
        MonoLine("Fix time (UTC)", v.fixUtcMs?.let { utcFormat(it) } ?: DASH)
        HorizontalDivider(color = HudColors.PanelBorder, modifier = Modifier.padding(vertical = 6.dp))
        if (!v.imuAvailable) {
            Text("No accelerometer reported by this device.", color = HudColors.Amber, fontSize = 12.sp)
        }
        MonoLine("G total / lon / lat", "${fmt(v.gForce, "%.2f")} · ${fmt(v.longitudinalG, "%+.2f")} · ${fmt(v.lateralG, "%+.2f")} g")
        MonoLine("Pitch / roll / yaw", "${fmt(v.pitchDeg, "%.1f")}° · ${fmt(v.rollDeg, "%.1f")}° · ${fmt(v.yawDeg, "%.0f")}°")
        MonoLine("Yaw rate", "${fmt(v.yawRateDps, "%.1f")} °/s")
        HorizontalDivider(color = HudColors.PanelBorder, modifier = Modifier.padding(vertical = 6.dp))
        MonoLine("UDP target", v.udpTarget ?: "not set (local only)")
        MonoLine("Packets sent", v.packetsSent.toString())
        v.lastSendError?.let { Text("UDP error: $it", color = HudColors.Red, fontSize = 12.sp) }
    }
}

@Composable
private fun MonoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(label, color = HudColors.TextMuted, fontSize = 12.sp, modifier = Modifier.weight(0.42f))
        Text(value, color = HudColors.TextPrimary, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(0.58f))
    }
}

// ---------------------------------------------------------------- AI routing

@Composable
private fun AiRoutingCard(
    metrics: UsageMetrics,
    online: Boolean,
    cloudKeySet: Boolean,
    nanoAvailability: GeminiNanoClient.Availability,
    nanoDetail: String,
    routeLog: String,
    incidentCount: Int,
    incidentsPath: String,
) {
    HudCard(title = "Hybrid AI Routing & Incident Black Box") {
        MonoLine("Phone internet", if (online) "validated" else "offline / dead zone")
        MonoLine("Cloud API key", if (cloudKeySet) "configured" else "not set → on-device")
        MonoLine("Gemini Nano (AICore)", nanoAvailability.name)
        Text(nanoDetail, color = HudColors.TextMuted, fontSize = 11.sp)
        HorizontalDivider(color = HudColors.PanelBorder, modifier = Modifier.padding(vertical = 6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile("Dead-zone", metrics.deadZoneTriggers.toString(), "triggers", Modifier.weight(1f))
            MetricTile("Online", metrics.onlineTriggers.toString(), "triggers", Modifier.weight(1f))
            MetricTile("Cost", String.format(Locale.US, "%.4f", metrics.totalEstimatedCostUsd), "USD est.", Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile("On-device", "${metrics.onDeviceNanoCalls}", "${metrics.nanoModelCalls} by Nano", Modifier.weight(1f))
            MetricTile("Nano avg", if (metrics.nanoModelCalls > 0) String.format(Locale.US, "%.0f", metrics.avgNanoLatencyMs) else DASH,
                "ms", Modifier.weight(1f))
            MetricTile("Cloud", "${metrics.cloudApiCalls}",
                if (metrics.cloudApiCalls > 0) String.format(Locale.US, "avg %.0f ms", metrics.avgCloudLatencyMs) else "calls",
                Modifier.weight(1f))
        }
        Spacer(Modifier.height(6.dp))
        Text("Last route: $routeLog", color = HudColors.TextMuted, fontSize = 11.sp)
        Text("$incidentCount incidents · $incidentsPath", color = HudColors.TextMuted, fontSize = 10.sp,
            fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun IncidentRow(inc: OutageIncident) {
    val cloud = inc.route == InferenceRoute.CLOUD_API
    val badgeColor = if (cloud) HudColors.Violet else HudColors.Cyan
    val badge = when {
        cloud -> "Cloud API · ${inc.engine.substringAfter(':')} · " +
            String.format(Locale.US, "%.5f USD est.", inc.estimatedCostUsd)
        inc.engine == HybridOutageEngine.ENGINE_NANO ->
            "Gemini Nano · ${if (inc.deadZone) "Offline" else "On-device"} · 0.00 USD"
        else -> "On-device template (Nano not ready) · 0.00 USD"
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = HudColors.Panel),
        border = BorderStroke(1.dp, if (inc.deadZone) HudColors.Amber.copy(alpha = 0.5f) else HudColors.PanelBorder),
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    localTime(inc.timestampUtcMs),
                    color = HudColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    if (inc.deadZone) "DEAD ZONE" else "ONLINE",
                    color = if (inc.deadZone) HudColors.Amber else HudColors.Green,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.weight(1f))
                Text("${inc.inferenceLatencyMs} ms", color = HudColors.TextMuted, fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                badge,
                color = badgeColor,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .background(badgeColor.copy(alpha = 0.10f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            )
            Spacer(Modifier.height(6.dp))
            Text(inc.driverBrief, color = HudColors.TextPrimary, fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                listOfNotNull(
                    inc.dominantWedgeLabel?.let { "wedge $it" },
                    inc.dropPercent?.let { String.format(Locale.US, "drop %.0f%%", it) },
                    inc.latencyMs?.let { String.format(Locale.US, "%.0f ms", it) },
                    inc.speedMph?.let { String.format(Locale.US, "%.0f mph", it) },
                    if (inc.latitude != null && inc.longitude != null)
                        String.format(Locale.US, "%.5f, %.5f", inc.latitude, inc.longitude) else "no GPS fix",
                ).joinToString(" · "),
                color = HudColors.TextMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "tools: " + inc.toolCalls.joinToString(" → ") { "${it.name} (${it.durationMs} ms)" },
                color = HudColors.TextMuted,
                fontSize = 10.sp,
            )
            Text("route: ${inc.routeReason}", color = HudColors.TextMuted, fontSize = 10.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ---------------------------------------------------------------- shared

@Composable
private fun HudCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = HudColors.Panel),
        border = BorderStroke(1.dp, HudColors.PanelBorder),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                title.uppercase(),
                color = HudColors.Cyan,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

private fun fmt(value: Float?, pattern: String): String =
    value?.takeIf { !it.isNaN() }?.let { String.format(Locale.US, pattern, it) } ?: DASH

private fun fmt(value: Double?, pattern: String): String =
    value?.takeIf { !it.isNaN() }?.let { String.format(Locale.US, pattern, it) } ?: DASH

private fun localTime(ms: Long): String = SimpleDateFormat("MMM d HH:mm:ss", Locale.US).format(Date(ms))

private fun utcFormat(ms: Long): String =
    SimpleDateFormat("HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        .format(Date(ms))
