package com.voxshift.voicechanger.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voxshift.voicechanger.model.ProcessingMode
import com.voxshift.voicechanger.model.PubgPackages
import com.voxshift.voicechanger.model.ShizukuStatus
import com.voxshift.voicechanger.model.TelemetryState
import com.voxshift.voicechanger.model.VoicePreset
import com.voxshift.voicechanger.model.VoiceSettings
import com.voxshift.voicechanger.ui.theme.AmberWarn
import com.voxshift.voicechanger.ui.theme.BorderHairline
import com.voxshift.voicechanger.ui.theme.DangerRed
import com.voxshift.voicechanger.ui.theme.MintOk
import com.voxshift.voicechanger.ui.theme.Obsidian
import com.voxshift.voicechanger.ui.theme.RoseAccent
import com.voxshift.voicechanger.ui.theme.SurfaceCard
import com.voxshift.voicechanger.ui.theme.SurfaceElevated
import com.voxshift.voicechanger.ui.theme.TextMuted
import com.voxshift.voicechanger.ui.theme.TextPrimary
import com.voxshift.voicechanger.ui.theme.VioletAccent
import com.voxshift.voicechanger.ui.theme.VoxShiftTheme
import kotlin.math.min
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            VoxShiftTheme {
                VoxShiftScreen(
                    viewModel = viewModel,
                    hasAudioPerm = {
                        ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                    }
                )
            }
        }
    }
}

@Composable
private fun VoxShiftScreen(
    viewModel: MainViewModel,
    hasAudioPerm: () -> Boolean
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val shizuku by viewModel.shizukuStatus.collectAsStateWithLifecycle()
    val overlayVisible by viewModel.overlayVisible.collectAsStateWithLifecycle()
    val diagnostics by viewModel.diagnosticsText.collectAsStateWithLifecycle()
    val banner by viewModel.statusBanner.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(banner) {
        banner?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearBanner()
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants[Manifest.permission.RECORD_AUDIO] == true) {
            viewModel.toggleEngine(true)
        }
    }

    val importVcLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.importOnnxModel(it, MainViewModel.VC_FILE) }
    }
    val importF0Launcher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.importOnnxModel(it, MainViewModel.F0_FILE) }
    }

    val onStartClicked = {
        if (telemetry.engineRunning) {
            viewModel.toggleEngine(false)
        } else if (hasAudioPerm()) {
            viewModel.toggleEngine(true)
        } else {
            val perms = buildList {
                add(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    add(Manifest.permission.POST_NOTIFICATIONS)
                }
            }.toTypedArray()
            permissionLauncher.launch(perms)
        }
    }

    Scaffold(
        containerColor = Obsidian,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            HeaderBar(
                telemetry = telemetry,
                enabled = settings.enabled,
                onStartStop = onStartClicked
            )

            TelemetryHudCard(telemetry = telemetry, settings = settings)

            ShizukuCard(
                status = shizuku,
                selectedPkg = settings.targetPackage,
                mutePhysMic = settings.mutePhysicalMicOnInject,
                onAuthorize = viewModel::authorizeShizuku,
                onOpenShizuku = viewModel::openShizukuApp,
                onRebind = viewModel::rebindRouting,
                onDiagnostics = viewModel::loadDiagnostics,
                onSelectPackage = viewModel::setTargetPackage,
                onToggleMutePhys = viewModel::setMutePhysicalMic
            )

            ModeAndPresetsCard(
                settings = settings,
                onSelectMode = viewModel::setMode,
                onSelectPreset = viewModel::selectPreset,
                onToggleVoice = viewModel::setVoiceEnabled
            )

            TuningSlidersCard(
                settings = settings,
                onPitch = viewModel::setPitch,
                onFormant = viewModel::setFormant,
                onNoise = viewModel::setNoiseSuppression,
                onGain = viewModel::setMicGainDb,
                onBreath = viewModel::setBreathiness
            )

            MonitorAndGameCard(
                monitorEnabled = settings.monitorEnabled,
                overlayVisible = overlayVisible,
                telemetry = telemetry,
                onToggleMonitor = viewModel::setMonitorEnabled,
                onToggleOverlay = viewModel::toggleOverlay,
                onBatteryOptimize = viewModel::requestIgnoreBatteryOptimizations
            )

            OnnxModelCard(
                telemetry = telemetry,
                onImportVc = { importVcLauncher.launch(arrayOf("application/octet-stream", "*/*")) },
                onImportF0 = { importF0Launcher.launch(arrayOf("application/octet-stream", "*/*")) }
            )

            Spacer(Modifier.height(16.dp))
        }
    }

    diagnostics?.let { text ->
        AlertDialog(
            onDismissRequest = viewModel::dismissDiagnostics,
            containerColor = SurfaceCard,
            title = { Text("Shizuku AudioPolicy Diagnostics", color = TextPrimary, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    text = text,
                    color = TextMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.verticalScroll(rememberScrollState())
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismissDiagnostics) {
                    Text("Close", color = RoseAccent)
                }
            }
        )
    }
}

@Composable
private fun HeaderBar(
    telemetry: TelemetryState,
    enabled: Boolean,
    onStartStop: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = RoseAccent, modifier = Modifier.size(26.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "VoxShift AI",
                    style = MaterialTheme.typography.headlineSmall,
                    color = TextPrimary,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = "SM8450 • Oboe AAudio • PUBG Virtual Mic",
                color = TextMuted,
                fontSize = 12.sp
            )
        }
        Button(
            onClick = onStartStop,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (telemetry.engineRunning) DangerRed else RoseAccent
            ),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = if (telemetry.engineRunning) "Stop" else if (enabled) "Start Engine" else "Start Bypass",
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun TelemetryHudCard(telemetry: TelemetryState, settings: VoiceSettings) {
    StudioCard {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            MetricTile(
                label = "TOTAL LAT",
                value = if (telemetry.engineRunning) "${telemetry.totalLatencyMs.roundToInt()} ms" else "--",
                accent = if (telemetry.totalLatencyMs <= 40f || settings.mode == ProcessingMode.AI_NEURAL) MintOk else AmberWarn
            )
            MetricTile(
                label = "IO BURST",
                value = if (telemetry.engineRunning) "${telemetry.ioLatencyMs.roundToInt()} ms" else "--",
                accent = VioletAccent
            )
            MetricTile(
                label = "XRUNS",
                value = "${telemetry.xrunCount}",
                accent = if (telemetry.xrunCount == 0) MintOk else AmberWarn
            )
            MetricTile(
                label = "TEMP",
                value = if (telemetry.socTempC > 0f) "${telemetry.socTempC.roundToInt()}°C" else telemetry.thermalStatusLabel,
                accent = if (telemetry.socTempC in 1f..60f || telemetry.socTempC < 0f) MintOk else DangerRed
            )
        }

        Spacer(Modifier.height(10.dp))

        MeterRow(label = "IN ", level = min(1f, telemetry.inputRms * 5.0f), color = VioletAccent)
        Spacer(Modifier.height(4.dp))
        MeterRow(label = "OUT", level = min(1f, telemetry.outputRms * 5.0f), color = RoseAccent)

        Spacer(Modifier.height(6.dp))
        Text(
            text = if (telemetry.pipeActive) {
                "Virtual Mic Pipe ACTIVE • %.2f MB sent • %d Hz".format(telemetry.pipeBytesSentMb, telemetry.sampleRate)
            } else {
                "Virtual Mic Pipe IDLE • Start engine with Shizuku authorized"
            },
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = if (telemetry.pipeActive) MintOk else TextMuted
        )
    }
}

@Composable
private fun ShizukuCard(
    status: ShizukuStatus,
    selectedPkg: String,
    mutePhysMic: Boolean,
    onAuthorize: () -> Unit,
    onOpenShizuku: () -> Unit,
    onRebind: () -> Unit,
    onDiagnostics: () -> Unit,
    onSelectPackage: (String) -> Unit,
    onToggleMutePhys: (Boolean) -> Unit
) {
    val dotColor = when {
        status.routingActive -> MintOk
        status.userServiceBound -> VioletAccent
        status.binderAlive -> AmberWarn
        else -> DangerRed
    }
    StudioCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(10.dp).clip(CircleShape).background(dotColor))
            Icon(Icons.Rounded.Security, contentDescription = null, tint = dotColor, modifier = Modifier.size(18.dp))
            Text("Shizuku AudioPolicy Router", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = status.message,
            color = TextMuted,
            fontSize = 12.sp
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                !status.binderAlive -> OutlinedButton(onClick = onOpenShizuku) { Text("Open Shizuku") }
                !status.permissionGranted -> Button(
                    onClick = onAuthorize,
                    colors = ButtonDefaults.buttonColors(containerColor = VioletAccent)
                ) { Text("Authorize") }
                else -> OutlinedButton(onClick = onRebind) { Text("Refresh Route") }
            }
            OutlinedButton(onClick = onDiagnostics) {
                Icon(Icons.Rounded.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Diagnose")
            }
        }

        Spacer(Modifier.height(10.dp))
        Text("Target App UID Rule", color = TextMuted, fontSize = 12.sp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PubgPackages.options.forEach { (pkg, label) ->
                FilterChip(
                    selected = selectedPkg == pkg,
                    onClick = { onSelectPackage(pkg) },
                    label = { Text(label, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = VioletAccent.copy(alpha = 0.35f),
                        selectedLabelColor = TextPrimary
                    )
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Text("Mute physical mic bleed", color = TextPrimary, fontSize = 13.sp)
                Text("Enable if teammates hear raw voice under REMOTE_SUBMIX", color = TextMuted, fontSize = 11.sp)
            }
            Switch(
                checked = mutePhysMic,
                onCheckedChange = onToggleMutePhys,
                colors = SwitchDefaults.colors(checkedTrackColor = RoseAccent)
            )
        }
    }
}

@Composable
private fun ModeAndPresetsCard(
    settings: VoiceSettings,
    onSelectMode: (ProcessingMode) -> Unit,
    onSelectPreset: (VoicePreset) -> Unit,
    onToggleVoice: (Boolean) -> Unit
) {
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    if (settings.enabled) Icons.Rounded.Mic else Icons.Rounded.MicOff,
                    contentDescription = null,
                    tint = if (settings.enabled) RoseAccent else TextMuted
                )
                Spacer(Modifier.width(8.dp))
                Text("Voice Changer Active", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
            }
            Switch(
                checked = settings.enabled,
                onCheckedChange = onToggleVoice,
                colors = SwitchDefaults.colors(checkedTrackColor = RoseAccent)
            )
        }

        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ProcessingMode.entries.forEach { mode ->
                FilterChip(
                    selected = settings.mode == mode,
                    onClick = { onSelectMode(mode) },
                    label = { Text(mode.label, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = RoseAccent.copy(alpha = 0.3f),
                        selectedLabelColor = TextPrimary
                    )
                )
            }
        }
        Text(settings.mode.latencyNote, color = TextMuted, fontSize = 11.sp)

        Spacer(Modifier.height(10.dp))
        Text("Presets", color = TextMuted, fontSize = 12.sp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf(VoicePreset.SOFT_GIRL, VoicePreset.NATURAL_FEMALE, VoicePreset.ANIME_CUTE).forEach { preset ->
                FilterChip(
                    selected = settings.preset == preset,
                    onClick = { onSelectPreset(preset) },
                    label = { Text(preset.displayName, fontSize = 12.sp) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = RoseAccent,
                        selectedLabelColor = Color.White
                    )
                )
            }
        }
    }
}

@Composable
private fun TuningSlidersCard(
    settings: VoiceSettings,
    onPitch: (Float) -> Unit,
    onFormant: (Float) -> Unit,
    onNoise: (Float) -> Unit,
    onGain: (Float) -> Unit,
    onBreath: (Float) -> Unit
) {
    StudioCard {
        Text("Voice DSP & Timbre Tuning", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Spacer(Modifier.height(8.dp))
        SliderRow(
            label = "Pitch (Semitones)",
            valueText = "%+.1f st".format(settings.pitchSemitones),
            value = settings.pitchSemitones,
            range = -6f..12f,
            onValueChange = onPitch
        )
        SliderRow(
            label = "Formant / Timbre Smoothness",
            valueText = "${(settings.formantShift * 100).roundToInt()}%",
            value = settings.formantShift,
            range = 0f..1f,
            onValueChange = onFormant
        )
        SliderRow(
            label = "Noise Suppression & Gate",
            valueText = "${(settings.noiseSuppression * 100).roundToInt()}%",
            value = settings.noiseSuppression,
            range = 0f..1f,
            onValueChange = onNoise
        )
        SliderRow(
            label = "Mic Gain",
            valueText = "%+.1f dB".format(settings.micGainDb),
            value = settings.micGainDb,
            range = -12f..18f,
            onValueChange = onGain
        )
        SliderRow(
            label = "Air / Breathiness",
            valueText = "${(settings.breathiness * 100).roundToInt()}%",
            value = settings.breathiness,
            range = 0f..0.4f,
            onValueChange = onBreath
        )
    }
}

@Composable
private fun MonitorAndGameCard(
    monitorEnabled: Boolean,
    overlayVisible: Boolean,
    telemetry: TelemetryState,
    onToggleMonitor: (Boolean) -> Unit,
    onToggleOverlay: (Boolean) -> Unit,
    onBatteryOptimize: () -> Unit
) {
    StudioCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.Headphones, contentDescription = null, tint = VioletAccent)
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("Hear Yourself (Live Monitor)", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    Text("Use wired/USB-C headphones to avoid howling", color = TextMuted, fontSize = 11.sp)
                }
            }
            Switch(
                checked = monitorEnabled,
                onCheckedChange = onToggleMonitor,
                colors = SwitchDefaults.colors(checkedTrackColor = VioletAccent)
            )
        }

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { onToggleOverlay(!overlayVisible) },
                colors = ButtonDefaults.buttonColors(containerColor = if (overlayVisible) MintOk.copy(alpha = 0.25f) else SurfaceElevated),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.PictureInPictureAlt, contentDescription = null, tint = if (overlayVisible) MintOk else TextPrimary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (overlayVisible) "Hide Bubble" else "Game Bubble", color = if (overlayVisible) MintOk else TextPrimary, fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = onBatteryOptimize,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Rounded.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("MyUX Battery", fontSize = 12.sp)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Thermal: ${telemetry.thermalStatusLabel} • Motorola MyUX: set app battery to 'Unrestricted'",
            color = TextMuted,
            fontSize = 11.sp
        )
    }
}

@Composable
private fun OnnxModelCard(
    telemetry: TelemetryState,
    onImportVc: () -> Unit,
    onImportF0: () -> Unit
) {
    StudioCard {
        Text("ONNX Neural Models (Optional)", color = TextPrimary, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Backend: ${telemetry.onnxBackend}",
            color = if (telemetry.modelsLoaded) MintOk else AmberWarn,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = "Import quantized RVC-lite / So-VITS-SVC (vc_model.onnx) and RMVPE-lite / CREPE-tiny (f0_model.onnx).",
            color = TextMuted,
            fontSize = 11.sp
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onImportVc, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Import VC", fontSize = 12.sp)
            }
            OutlinedButton(onClick = onImportF0, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Import F0", fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun StudioCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceCard),
        border = BorderStroke(1.dp, BorderHairline)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            content()
        }
    }
}

@Composable
private fun MetricTile(label: String, value: String, accent: Color) {
    Column(horizontalAlignment = Alignment.Start) {
        Text(label, color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.Medium)
        Text(value, color = accent, fontSize = 16.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun MeterRow(label: String, level: Float, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, color = TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(28.dp))
        LinearProgressIndicator(
            progress = { level.coerceIn(0f, 1f) },
            color = color,
            trackColor = SurfaceElevated,
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
        )
    }
}

@Composable
private fun SliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = TextPrimary, fontSize = 13.sp)
            Text(valueText, color = RoseAccent, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = RoseAccent,
                activeTrackColor = RoseAccent,
                inactiveTrackColor = SurfaceElevated
            )
        )
    }
}
