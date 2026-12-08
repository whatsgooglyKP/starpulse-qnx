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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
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
import com.starpulse.qnx.RecordingSession
import com.starpulse.qnx.StarPulseViewModel
import com.starpulse.qnx.network.BridgeDiscovery
import com.starpulse.qnx.report.SessionInfo
import com.starpulse.qnx.report.BlackBoxParsers
import com.starpulse.qnx.report.DriveRules
import com.starpulse.qnx.report.DropMetric
import com.starpulse.qnx.report.NominatimRoadNamer
import com.starpulse.qnx.report.SignalDrop
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    val session by vm.session.collectAsStateWithLifecycle()
    val signalDrops by vm.signalDrops.collectAsStateWithLifecycle()
    val savedSessions by vm.savedSessions.collectAsStateWithLifecycle()
    val discoveryNote by vm.discoveryNote.collectAsStateWithLifecycle()
    val findingBridge by vm.findingBridge.collectAsStateWithLifecycle()
    val liveResetGeneration by vm.liveResetGeneration.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val hasReportData = sessionHasData || route.points.isNotEmpty() || incidents.isNotEmpty()
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    var confirmReset by remember { mutableStateOf(false) }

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

    // Start only. While recording, the only way to end it is the bottom
    // "Stop & Generate Report" button (no stop-only control anywhere).
    val onToggle: () -> Unit = {
        if (streaming) {
            Unit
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(HudColors.Background)
            .safeDrawingPadding(),
    ) {
    val showStopBar = streaming || (reportState is ReportUiState.Generating)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 14.dp, end = 14.dp, top = 12.dp,
            bottom = if (showStopBar) 96.dp else 12.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Header(
                starlinkLive = starlinkLive,
                bridgeReachable = streaming && starlink.bridgeReachable,
                vehicleStreaming = streaming && vehicle.udpTarget != null && vehicle.lastSendError == null,
                gpsFix = streaming && vehicle.hasFix,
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
                discoveryNote = discoveryNote,
                findingLaptop = findingBridge,
                onFindLaptop = vm::findBridgeNow,
                resetGeneration = liveResetGeneration,
            )
        }
        item { PhoneReadoutsCard(streaming, vehicle, phoneCardTitle(context.contentResolver)) }
        item { DishMetricsCard(streaming, starlink) }
        item { SignalDropsCard(signalDrops, streaming, liveResetGeneration, vm::roadNameFor) }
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
            DriveReportCard(
                hasData = hasReportData || session?.id != null,
                streaming = streaming,
                session = session,
                savedSessions = savedSessions,
                onSelectSession = vm::selectSession,
                state = reportState,
                onGenerate = vm::generateReport,
                onShare = { uri ->
                    try {
                        context.startActivity(vm.shareReport(uri))
                    } catch (_: ActivityNotFoundException) {
                    }
                },
            )
        }
        item {
            ResetForNewDriveButton(
                enabled = !streaming,
                onClick = { confirmReset = true },
            )
        }
        item { Spacer(Modifier.height(24.dp)) }
    }

    if (showStopBar) {
        StopAndGenerateBar(
            generating = reportState is ReportUiState.Generating,
            step = (reportState as? ReportUiState.Generating)?.step,
            onClick = vm::stopAndGenerateReport,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    SnackbarHost(
        hostState = snackbarHostState,
        modifier = Modifier
            .align(Alignment.BottomCenter)
            .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = if (showStopBar) 92.dp else 12.dp),
    ) { data ->
        Snackbar(
            snackbarData = data,
            containerColor = Color.Black,
            contentColor = Color.White,
        )
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            containerColor = Color.Black,
            titleContentColor = Color.White,
            textContentColor = Color.White,
            title = {
                Text("Reset for a New Drive?", fontWeight = FontWeight.Bold, color = Color.White)
            },
            text = {
                Text(
                    "Clears the saved laptop IP, the map trail and the live readings. Your saved drives and reports are kept.",
                    color = Color.White,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmReset = false
                        if (vm.resetForNewDrive()) {
                            snackbarScope.launch {
                                snackbarHostState.showSnackbar("Ready for a New Drive")
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HudColors.Cyan,
                        contentColor = Color.White,
                    ),
                ) { Text("Reset", fontWeight = FontWeight.Bold, color = Color.White) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) {
                    Text("Cancel", fontWeight = FontWeight.Bold, color = Color.White)
                }
            },
        )
    }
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
            "Drive-tested Starlink coverage logger",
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
            StatusPill(label = "SIGNAL DROP", value = "logging place + time", color = HudColors.Red)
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
    discoveryNote: String? = null,
    findingLaptop: Boolean = false,
    onFindLaptop: () -> Unit = {},
    resetGeneration: Int = 0,
) {
    var host by rememberSaveable { mutableStateOf(settings.qnxHost) }
    var key by rememberSaveable { mutableStateOf(settings.cloudApiKey) }
    var lastSavedHost by rememberSaveable { mutableStateOf(settings.qnxHost) }
    LaunchedEffect(settings) {
        // Follow auto-discovery / saves unless the user is mid-edit with a different value.
        if (host.isEmpty() || host.trim() == lastSavedHost) host = settings.qnxHost
        lastSavedHost = settings.qnxHost
        if (key.isEmpty()) key = settings.cloudApiKey
    }
    LaunchedEffect(resetGeneration) {
        if (resetGeneration > 0) {
            host = settings.qnxHost
            lastSavedHost = settings.qnxHost
        }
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
            label = { Text("QNX bridge host IP (blank = find automatically)") },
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
                "Leave blank: when you start streaming the app looks for the laptop relay on this Wi-Fi " +
                    "(UDP broadcast, port ${BridgeDiscovery.DISCOVERY_PORT}). Or type the laptop's Wi-Fi IP.",
                color = HudColors.Amber,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        discoveryNote?.let {
            Text(it, color = HudColors.TextMuted, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
        }
        Spacer(Modifier.height(8.dp))
        StandoutActionButton(
            label = if (findingLaptop) "Searching this Wi-Fi…" else "Find laptop on this Wi-Fi",
            onClick = { dismissKeyboard(); onFindLaptop() },
            enabled = !findingLaptop,
            loading = findingLaptop,
            icon = FindLaptopIcon,
        )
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
            if (streaming) {
                // Not a button: recording ends only with "Stop & Generate Report" at the bottom.
                Box(
                    modifier = Modifier
                        .weight(1.4f)
                        .border(1.5.dp, HudColors.Cyan, RoundedCornerShape(20.dp))
                        .padding(vertical = 10.dp, horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Recording…", color = Color.White, fontWeight = FontWeight.Bold)
                }
            } else {
                Button(
                    onClick = { dismissKeyboard(); onToggle() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = HudColors.Cyan,
                        contentColor = Color.White,
                    ),
                    modifier = Modifier.weight(1.4f),
                ) {
                    Text("Start Live Streaming", color = Color.White, fontWeight = FontWeight.Bold)
                }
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
            speedMps = if (streaming) v.speedMps else null,
            bearingDeg = if (streaming) v.bearingDeg else null,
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
    HudCard(title = "Hybrid AI routing & live incident log") {
        Text(
            "All drives (running total)",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 6.dp),
        )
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
        Text(
            "All drives (running total) · $incidentCount incidents · $incidentsPath",
            color = HudColors.TextMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun SignalDropsCard(
    drops: List<SignalDrop>,
    streaming: Boolean,
    resetGeneration: Int,
    roadNameFor: suspend (Double, Double) -> String?,
) {
    // Road names are looked up after the recording stops (Nominatim, 1 request/s, cached).
    // Keyed on resetGeneration so Reset for New Drive drops pending lookups and cached names.
    val names = remember(resetGeneration) { mutableStateMapOf<String, String>() }
    LaunchedEffect(drops, streaming, resetGeneration) {
        if (streaming || drops.isEmpty()) {
            names.clear()
            return@LaunchedEffect
        }
        drops.take(MAX_NAMED_DROPS).forEach { d ->
            val lat = d.latitude ?: return@forEach
            val lon = d.longitude ?: return@forEach
            val k = NominatimRoadNamer.key(lat, lon)
            if (k !in names) roadNameFor(lat, lon)?.let { names[k] = it }
        }
    }
    val links = drops.count { it.metric == DropMetric.LINK }
    HudCard(title = "Signal drops this session") {
        Text(
            "Signal drops: ${drops.size}  ·  Dish disconnects: $links",
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            "Each drop is pinned to the place and time it happened, from the same dish + GPS sample. " +
                "Road names appear after you stop recording.",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
        )
        if (drops.isEmpty()) {
            Text(
                "No signal drops yet. A drop is logged when the dish disconnects, ping reaches 150 ms, " +
                    "packet loss reaches 25%, or the sky view is blocked.",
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
                    drops.forEachIndexed { index, d ->
                        if (index > 0) {
                            HorizontalDivider(color = HudColors.PanelBorder, modifier = Modifier.padding(vertical = 6.dp))
                        }
                        val place = if (d.latitude != null && d.longitude != null)
                            names[NominatimRoadNamer.key(d.latitude, d.longitude)]
                                ?: BlackBoxParsers.formatCoord(d.latitude, d.longitude)
                        else "no GPS fix"
                        SignalDropRow(d, place)
                    }
                }
            }
        }
    }
}

@Composable
private fun SignalDropRow(d: SignalDrop, place: String) {
    val dur = d.durationMs?.let { DriveRules.formatSeconds(it) } ?: DASH
    val peak = when (d.metric) {
        DropMetric.PING -> d.peakValue?.let { String.format(Locale.US, "%.0f ms", it) }
        DropMetric.LOSS -> d.peakValue?.let { DriveRules.pct(it) + " loss" }
        else -> null
    }
    val obst = d.obstructionPct?.let { "obstruction " + DriveRules.pct(it) } ?: "obstruction $DASH"
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                localTime(d.startMs),
                color = Color.White,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
            )
            Spacer(Modifier.width(8.dp))
            Text(d.metric.label, color = HudColors.Cyan, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Text(place, color = Color.White, fontSize = 12.sp)
        Text(
            listOfNotNull("Duration $dur", peak, obst).joinToString("  ·  "),
            color = HudColors.TextMuted,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun ResetForNewDriveButton(enabled: Boolean, onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth()) {
        StandoutActionButton(
            label = "Reset for New Drive",
            onClick = onClick,
            enabled = enabled,
        )
        if (!enabled) {
            Text(
                "End the recording with Stop & Generate Report at the bottom of the screen to reset.",
                color = HudColors.TextMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/**
 * Full-width white-on-black action used for Find laptop and Reset for New Drive
 * so both stand out on the black HUD. Palette: white #FFFFFF, black #000000.
 */
@Composable
private fun StandoutActionButton(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    loading: Boolean = false,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier,
) {
    val content = if (enabled) Color.Black else Color(0xFF424242)
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = Color.White,
            contentColor = Color.Black,
            disabledContainerColor = Color(0xFF9E9E9E),
            disabledContentColor = Color(0xFF424242),
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .height(64.dp),
    ) {
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                color = content,
                strokeWidth = 2.dp,
            )
            Spacer(Modifier.width(10.dp))
        } else if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(10.dp))
        }
        Text(
            label,
            color = content,
            fontWeight = FontWeight.Bold,
            fontSize = 18.sp,
        )
    }
}

/** Inline search icon (no material-icons dependency). */
private val FindLaptopIcon: ImageVector = ImageVector.Builder(
    name = "FindLaptop",
    defaultWidth = 24.dp,
    defaultHeight = 24.dp,
    viewportWidth = 24f,
    viewportHeight = 24f,
).apply {
    path(fill = SolidColor(Color.Black)) {
        // Material-style search: circle + handle
        moveTo(15.5f, 14f)
        horizontalLineToRelative(-0.79f)
        lineToRelative(-0.28f, -0.27f)
        curveTo(15.41f, 12.59f, 16f, 11.11f, 16f, 9.5f)
        curveTo(16f, 5.91f, 13.09f, 3f, 9.5f, 3f)
        reflectiveCurveTo(3f, 5.91f, 3f, 9.5f)
        reflectiveCurveTo(5.91f, 16f, 9.5f, 16f)
        curveToRelative(1.61f, 0f, 3.09f, -0.59f, 4.23f, -1.57f)
        lineToRelative(0.27f, 0.28f)
        verticalLineToRelative(0.79f)
        lineToRelative(5f, 4.99f)
        lineTo(20.49f, 19f)
        lineToRelative(-4.99f, -5f)
        close()
        moveTo(9.5f, 14f)
        curveTo(7.01f, 14f, 5f, 11.99f, 5f, 9.5f)
        reflectiveCurveTo(7.01f, 5f, 9.5f, 5f)
        reflectiveCurveTo(14f, 7.01f, 14f, 9.5f)
        reflectiveCurveTo(11.99f, 14f, 9.5f, 14f)
        close()
    }
}.build()

@Composable
private fun DriveReportCard(
    hasData: Boolean,
    streaming: Boolean,
    session: RecordingSession?,
    savedSessions: List<SessionInfo>,
    onSelectSession: (String) -> Unit,
    state: ReportUiState,
    onGenerate: () -> Unit,
    onShare: (android.net.Uri) -> Unit,
) {
    val sessionStopped = session?.stopMs != null
    val enabled = sessionStopped && state !is ReportUiState.Generating
    HudCard(title = "Drive Report") {
        Text(
            "Builds a report for one drive, start to stop: a map of the route with the section that needs the most " +
                "attention, plain-language findings, what to check on your next drive and where to test next. Uses the " +
                "QNX outage_monitor capture when reachable, otherwise this phone's own log, which is saved about " +
                "every 30 s, as each incident happens, at stop, and whenever the app leaves the screen, so it works offline and after the app closes.",
            color = HudColors.TextMuted,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))
        // While recording this card has no button: the bottom bar is the only way to stop.
        if (!streaming) {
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
                        else -> "Generate Report"
                    },
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        val status = when {
            streaming -> "Recording, saved on this phone about every 30 s, and immediately when an incident is logged or the app leaves the screen. Use Stop & Generate Report at the bottom of the screen to end it."
            !sessionStopped -> "Start and stop a recording to generate its report."
            state is ReportUiState.Generating -> state.step
            state is ReportUiState.Saved -> "Saved to Downloads/StarPulse/${state.pdfName} and ${state.jsonName}" +
                (state.sourceNote?.let { "\n$it" } ?: "") +
                (state.bridgeNote?.let { "\n$it" } ?: "")
            state is ReportUiState.Failed -> state.message
            !hasData -> "No phone data in this session; the report will use the QNX capture if it is reachable."
            session?.recovered == true ->
                "Ready: Recovered after app closed. This report ends at the last saved reading."
            else -> "Ready: the report covers the selected recording, start to stop."
        }
        Text(status, color = HudColors.TextMuted, fontSize = 12.sp)
        val choices = savedSessions.filter { it.stopMs != null }
        if (!streaming && choices.size > 1) {
            Spacer(Modifier.height(8.dp))
            Text("Saved drives on this phone", color = HudColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            choices.forEach { info ->
                val selected = info.id == session?.id
                OutlinedButton(
                    onClick = { onSelectSession(info.id) },
                    border = BorderStroke(1.dp, if (selected) HudColors.Cyan else HudColors.PanelBorder),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                ) {
                    Text(
                        sessionLabel(info) + if (selected) "  ✓" else "",
                        color = Color.White,
                        fontSize = 12.sp,
                    )
                }
            }
        }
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
            "Informational drive record — not an emergency or rescue service. Map data © OpenStreetMap contributors.",
            color = HudColors.TextMuted,
            fontSize = 10.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

/** "Dec 5, 10:42 AM – 11:07 AM EST (25 min)" in the phone's time zone. */
internal fun sessionLabel(info: SessionInfo, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): String {
    val day = java.text.SimpleDateFormat("MMM d, h:mm a", java.util.Locale.US).apply { timeZone = zone }
    val t = java.text.SimpleDateFormat("h:mm a z", java.util.Locale.US).apply { timeZone = zone }
    val stop = info.stopMs ?: return day.format(java.util.Date(info.startMs)) + " (recording)"
    val mins = ((stop - info.startMs) / 60_000L).coerceAtLeast(0)
    return day.format(java.util.Date(info.startMs)) + " – " + t.format(java.util.Date(stop)) + " ($mins min)" +
        if (info.recovered) " · Recovered after app closed" else ""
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

private const val MAX_NAMED_DROPS = 12


/** The only way to end a recording: stops it and generates the Drive Report. Blue, never red. */
@Composable
private fun StopAndGenerateBar(
    generating: Boolean,
    step: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black)
            .border(1.dp, HudColors.PanelBorder)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        Button(
            onClick = onClick,
            enabled = !generating,
            colors = ButtonDefaults.buttonColors(
                containerColor = HudColors.Cyan,
                contentColor = Color.White,
                disabledContainerColor = HudColors.Cyan,
                disabledContentColor = Color.White,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
        ) {
            Text(
                if (generating) (step ?: "Generating report…") else "Stop & Generate Report",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 17.sp,
            )
        }
    }
}
