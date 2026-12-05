package com.starpulse.qnx.ui

import android.Manifest
import android.os.Build
import android.provider.Settings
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.ActivityNotFoundException
import com.starpulse.qnx.ReportUiState
import com.starpulse.qnx.StarPulseViewModel
import com.starpulse.qnx.report.BlackBoxParsers
import kotlinx.coroutines.delay
import com.starpulse.qnx.ai.GeminiNanoClient
import com.starpulse.qnx.ai.HybridOutageEngine
import com.starpulse.qnx.ai.OutageIncident
import com.starpulse.qnx.ai.UsageMetrics
import com.starpulse.qnx.data.SettingsStore
import com.starpulse.qnx.data.StarPulseSettings
import com.starpulse.qnx.network.QnxStarlinkClient
import com.starpulse.qnx.network.StarlinkSnapshot
import com.starpulse.qnx.sensors.VehicleSnapshot
import com.starpulse.qnx.sensors.VehicleTelemetryStreamer
import com.starpulse.qnx.ui.theme.HudColors
import com.starpulse.qnx.ui.theme.StarPulseTheme
import androidx.compose.ui.tooling.preview.Preview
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
    val sessionHasData by vm.sessionRecorder.hasData.collectAsStateWithLifecycle()
    val reportState by vm.reportState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val hasReportData = sessionHasData || route.points.isNotEmpty() || incidents.isNotEmpty()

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
        item { PhoneReadoutsCard(streaming, vehicle, phoneCardTitle(context.contentResolver)) }
        item { DishMetricsCard(streaming, starlink) }
        item { DriveLogCard(incidents) }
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
        item {
            BlackBoxReportCard(
                hasData = hasReportData,
                streaming = streaming,
                state = reportState,
                onGenerate = vm::generateBlackBoxReport,
                onShare = { uri ->
                    try {
                        context.startActivity(vm.shareReport(uri))
                    } catch (_: ActivityNotFoundException) {
                    }
                },
            )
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
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    var hostFocused by remember { mutableStateOf(false) }
    var keyFocused by remember { mutableStateOf(false) }
    LaunchedEffect(hostFocused, keyFocused) {
        if (!hostFocused && !keyFocused) {
            delay(80)
            if (!hostFocused && !keyFocused) keyboard?.hide()
        }
    }
    fun dismissKeyboard() {
        keyboard?.hide()
        focusManager.clearFocus()
    }

    HudCard(title = "Target & Settings") {
        OutlinedTextField(
            value = host,
            onValueChange = { host = it },
            label = { Text("QNX bridge host IP") },
            placeholder = { Text(SettingsStore.DEFAULT_HOST_HINT) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { hostFocused = it.isFocused },
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = key,
            onValueChange = { key = it },
            label = { Text("Cloud API key (optional: OpenAI sk-… or Gemini)") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { dismissKeyboard() }),
            modifier = Modifier
                .fillMaxWidth()
                .onFocusChanged { keyFocused = it.isFocused },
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
                onClick = { dismissKeyboard(); onSave(host, key) },
                enabled = dirty,
                border = BorderStroke(1.dp, if (dirty) HudColors.Cyan else HudColors.PanelBorder),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = Color.White,
                    disabledContentColor = Color(0xFF8A94A6),
                ),
                modifier = Modifier.weight(1f),
            ) { Text("Save", fontWeight = FontWeight.Bold) }
            Button(
                onClick = { dismissKeyboard(); onToggle() },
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
private fun PhoneReadoutsCard(streaming: Boolean, v: VehicleSnapshot, title: String) {
    HudCard(title = title) {
        Text(
            "GPS speed and IMU G-force from this phone, not from the Starlink dish.",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            LargeReadout(
                label = "Speed",
                value = if (streaming && v.hasFix) fmt(v.speedMph, "%.1f") else DASH,
                unit = when {
                    streaming && !v.hasFix -> "Acquiring GPS fix…"
                    else -> "mph"
                },
                modifier = Modifier.weight(1f),
            )
            LargeReadout(
                label = "G-Force",
                value = if (streaming) fmt(v.gForce, "%.2f") else DASH,
                unit = "g",
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(12.dp))
        CamrySpeedometer(
            speedMps = v.speedMps,
            bearingDeg = v.bearingDeg,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
    }
}

@Composable
private fun DishMetricsCard(streaming: Boolean, s: StarlinkSnapshot) {
    val live = streaming && s.connected
    HudCard(title = "Starlink Mini dish") {
        Text(
            "Dish metrics relayed by QNX /dev/starlink (QNX runs in a VM on the laptop).",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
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
        // User-friendly order: link health, ping, drop, throughput, obstruction, then uptime.
        val healthValue = when {
            live -> "LIVE"
            streaming && s.bridgeReachable -> "OFFLINE"
            else -> DASH
        }
        val healthUnit = when {
            live && s.isSnrAboveNoiseFloor == true -> "SNR above noise floor"
            live && s.isSnrAboveNoiseFloor == false -> "SNR below noise floor"
            live -> s.status
            streaming && s.bridgeReachable -> "Bridge up · dish not connected"
            else -> "connection"
        }
        MetricTile("Link", healthValue, healthUnit, Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile(
                "Ping",
                if (live) fmt(s.popPingLatencyMs, "%.0f") else DASH,
                "ms",
                Modifier.weight(1f),
                alert = live && (s.popPingLatencyMs ?: 0f) >= HybridOutageEngine.LATENCY_THRESHOLD_MS,
            )
            MetricTile(
                "Drop",
                if (live) fmt(s.popPingDropRate?.times(100f), "%.1f") else DASH,
                "%",
                Modifier.weight(1f),
                alert = live && (s.popPingDropRate ?: 0f) >= HybridOutageEngine.DROP_THRESHOLD,
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile("Downlink", if (live) fmt(s.downlinkMbps, "%.1f") else DASH, "Mbps", Modifier.weight(1f))
            MetricTile("Uplink", if (live) fmt(s.uplinkMbps, "%.1f") else DASH, "Mbps", Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            MetricTile(
                "Obstructed",
                if (live) fmt(s.fractionObstructed?.times(100f), "%.1f") else DASH,
                "%",
                Modifier.weight(1f),
                alert = live && s.currentlyObstructed == true,
            )
            MetricTile("Uptime", if (live) fmtUptime(s.uptimeS) else DASH, "dish uptime", Modifier.weight(1f))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Firmware ${if (live) s.softwareVersion ?: DASH else DASH} · device ${if (live) s.deviceId ?: DASH else DASH}",
            color = HudColors.TextMuted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
        // These two are path timings, not dish-reported metrics — keep them labeled as such.
        val qnxPoll = if (live) s.pollLatencyUs?.let { "$it µs" } ?: DASH else DASH
        val bridgeRtt = if (streaming && s.bridgeReachable) s.httpRoundTripMs?.let { "$it ms" } ?: DASH else DASH
        Text(
            "QNX poll of dish $qnxPoll · phone → QNX bridge RTT $bridgeRtt",
            color = HudColors.TextMuted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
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

@Composable
private fun LargeReadout(label: String, value: String, unit: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(Color(0xFF0F1924), RoundedCornerShape(12.dp))
            .border(1.dp, HudColors.Cyan, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 16.dp)
            .heightIn(min = 108.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(label.uppercase(), color = HudColors.TextMuted, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Text(
            value,
            color = HudColors.TextPrimary,
            fontSize = 40.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
        )
        Text(unit, color = HudColors.TextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
private fun DriveLogCard(incidents: List<OutageIncident>) {
    val rows = remember(incidents) { BlackBoxParsers.incidentsFromPhone(incidents) }
    val areaCount = rows.count { BlackBoxParsers.isLinkLost(it.type) }
    HudCard(title = "Drive incidents & outage areas") {
        Text(
            "Drive incidents: ${incidents.size}  ·  Outage areas: $areaCount",
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            "Outage areas are stretches where the Starlink link was lost. Times, speeds and coordinates come from the live incident log.",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        if (incidents.isEmpty()) {
            Text(
                "No outages logged yet. The black box fires automatically on a real Starlink " +
                    "link loss, obstruction, ≥25% ping drop or ≥150 ms latency.",
                color = HudColors.TextMuted,
                fontSize = 13.sp,
            )
        } else {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .border(1.dp, HudColors.PanelBorder, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    rows.forEachIndexed { index, inc ->
                        if (index > 0) {
                            HorizontalDivider(color = HudColors.PanelBorder, modifier = Modifier.padding(vertical = 6.dp))
                        }
                        DriveLogRow(inc)
                    }
                }
            }
        }
    }
}

@Composable
private fun DriveLogRow(inc: com.starpulse.qnx.report.IncidentLine) {
    val loc = if (inc.latitude != null && inc.longitude != null)
        BlackBoxParsers.formatCoord(inc.latitude, inc.longitude) else "no GPS fix"
    val mph = inc.speedMph?.let { String.format(Locale.US, "%.0f mph", it) } ?: DASH
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                localTime(inc.timeMs),
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                inc.type,
                color = HudColors.Cyan,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Text(
            "Duration " + BlackBoxParsers.formatDuration(inc.durationMs) + "  ·  " + mph + "  ·  " + loc,
            color = HudColors.TextMuted,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun BlackBoxReportCard(
    hasData: Boolean,
    streaming: Boolean,
    state: ReportUiState,
    onGenerate: () -> Unit,
    onShare: (android.net.Uri) -> Unit,
) {
    val enabled = hasData && state !is ReportUiState.Generating
    HudCard(title = "Black Box Report") {
        Text(
            "Builds an informational drive record from the QNX outage_monitor capture when it is reachable, " +
                "otherwise from this phone's session. It can help review where a link dropped; it is not an emergency or rescue service.",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = onGenerate,
            enabled = enabled,
            colors = ButtonDefaults.buttonColors(
                containerColor = HudColors.Cyan,
                contentColor = Color.White,
                disabledContainerColor = Color(0xFF1A1A1A),
                disabledContentColor = Color(0xFF8A94A6),
            ),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                when (state) {
                    is ReportUiState.Generating -> "Generating report…"
                    else -> "Generate Black Box Report"
                },
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(8.dp))
        val status = when {
            !hasData -> "Start a drive to generate a report"
            state is ReportUiState.Generating -> "Assembling real QNX and Pixel session data…"
            state is ReportUiState.Saved -> "Saved to Downloads/StarPulse/${state.pdfName} and ${state.jsonName}"
            state is ReportUiState.Failed -> state.message
            streaming && hasData -> "Session data is on the phone. You can generate now, or stop streaming first."
            else -> "Ready to generate a report from the current session."
        }
        Text(status, color = HudColors.TextMuted, fontSize = 12.sp)
        if (state is ReportUiState.Saved) {
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { onShare(state.pdfUri) },
                border = BorderStroke(1.dp, HudColors.Cyan),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Share report", fontWeight = FontWeight.Bold, color = Color.White)
            }
        }
        Text(
            "Informational drive record — not an emergency or rescue service.",
            color = HudColors.TextMuted,
            fontSize = 10.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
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

private fun fmtUptime(seconds: Long?): String {
    if (seconds == null) return DASH
    val days = seconds / 86_400
    val hours = (seconds % 86_400) / 3_600
    val minutes = (seconds % 3_600) / 60
    return when {
        days > 0L -> "${days}d ${hours}h"
        hours > 0L -> "${hours}h ${minutes}m"
        else -> "${minutes}m"
    }
}

/** Reads the phone's user-visible name, then Build.MODEL, else a bare "From your phone". */
private fun phoneCardTitle(resolver: android.content.ContentResolver): String =
    formatPhoneCardTitle(
        Settings.Global.getString(resolver, "device_name"),
        Build.MODEL,
    )

/** Pure title formatter so unit tests can cover blank / whitespace fallbacks. */
internal fun formatPhoneCardTitle(deviceName: String?, model: String?): String {
    val name = deviceName?.trim()?.takeIf { it.isNotEmpty() }
        ?: model?.trim()?.takeIf { it.isNotEmpty() }
    return if (name == null) "From your phone" else "From your phone ($name)"
}

/**
 * Android Studio / layout preview only. Example values are labeled as such and are
 * never used by the shipped dashboard, which shows dashes until live hardware arrives.
 */
@Preview(name = "Phone + dish readouts", showBackground = true, backgroundColor = 0xFF000000, widthDp = 412)
@Composable
private fun PhoneAndDishReadoutsPreview() {
    // PREVIEW ONLY — clearly labeled example values, not live telemetry.
    val previewVehicle = VehicleSnapshot(
        streaming = true,
        hasFix = true,
        speedMps = 32.2f / VehicleSnapshot.MPS_TO_MPH,
        bearingDeg = 48f,
        gForce = 0.12f,
    )
    val previewDish = StarlinkSnapshot(
        connected = true,
        status = "live",
        bridgeReachable = true,
        deviceId = "preview-dish",
        softwareVersion = "2025.10.0",
        uptimeS = 12_600,
        popPingLatencyMs = 28f,
        popPingDropRate = 0.002f,
        downlinkMbps = 84.5f,
        uplinkMbps = 12.3f,
        currentlyObstructed = false,
        fractionObstructed = 0.014f,
        isSnrAboveNoiseFloor = true,
        pollLatencyUs = 4,
        httpRoundTripMs = 18,
    )
    StarPulseTheme {
        Column(
            modifier = Modifier
                .background(HudColors.Background)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "PREVIEW ONLY — example values, not live telemetry",
                color = HudColors.Cyan,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
            )
            PhoneReadoutsCard(streaming = true, v = previewVehicle, title = "From your phone (Pixel 10)")
            DishMetricsCard(streaming = true, s = previewDish)
        }
    }
}
