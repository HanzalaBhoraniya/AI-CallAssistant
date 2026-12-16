package com.latens0x.silentcallai.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.latens0x.silentcallai.ai.AiEngineState
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.notifications.CallNotificationManager
import com.latens0x.silentcallai.sip.DirectIpHelper
import com.latens0x.silentcallai.sip.SilentSipService
import com.latens0x.silentcallai.sip.SipStatus
import com.latens0x.silentcallai.telemetry.MemoryMonitor
import com.latens0x.silentcallai.telephony.CallContextHolder
import com.latens0x.silentcallai.ui.components.StatusIndicator
import com.latens0x.silentcallai.ui.components.TelemetryCard
import com.latens0x.silentcallai.ui.sandbox.VoiceSandboxController
import com.latens0x.silentcallai.ui.theme.AccentAmber
import com.latens0x.silentcallai.ui.theme.AccentGreen
import com.latens0x.silentcallai.ui.theme.AccentRed
import com.latens0x.silentcallai.ui.theme.PrimaryCyan
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(
    missingPermissions: List<String>,
    onRequestPermissions: () -> Unit,
    onNavigateToModels: () -> Unit,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext as SilentCallApplication
    val scope = rememberCoroutineScope()

    val aiState by app.voiceAgentEngine.engineState.collectAsState()
    val sipStatus by SilentSipService.sipStatus.collectAsState()
    val activeSipCall by SilentSipService.activeCallState.collectAsState()
    val isSimRinging by CallContextHolder.isSimRinging.collectAsState()
    val settings by app.settingsRepository.settingsFlow.collectAsState(
        initial = com.latens0x.silentcallai.core.AssistantSettings()
    )
    val modelStates by app.modelManager.modelStates.collectAsState()
    val allModelsReady = remember(modelStates) { app.modelManager.areAllModelsReady() }

    val sandboxController = remember {
        VoiceSandboxController(
            context = app,
            voiceAgentEngine = app.voiceAgentEngine,
            settingsRepository = app.settingsRepository,
            callDao = app.database.callDao()
        )
    }
    DisposableEffect(Unit) {
        onDispose { sandboxController.release() }
    }
    val sandboxState by sandboxController.uiState.collectAsState()
    var typedCallerLine by remember { mutableStateOf("") }
    var simulatedPhoneNumber by remember { mutableStateOf("") }
    var lastCrashReport by remember { mutableStateOf(app.crashDiagnostics.readLastReport()) }
    var directEndpoints by remember {
        mutableStateOf(DirectIpHelper.getActiveDirectSipEndpoints(SilentSipService.DIRECT_SIP_PORT))
    }

    var telemetry by remember {
        mutableStateOf(
            MemoryMonitor.getMemoryStats(
                context = context,
                isAiWarm = app.voiceAgentEngine.isWarm(),
                activeAiRamMb = app.voiceAgentEngine.estimatedActiveAiRamMb()
            )
        )
    }

    LaunchedEffect(Unit) {
        while (true) {
            telemetry = MemoryMonitor.getMemoryStats(
                context = context,
                isAiWarm = app.voiceAgentEngine.isWarm(),
                activeAiRamMb = app.voiceAgentEngine.estimatedActiveAiRamMb()
            )
            directEndpoints = DirectIpHelper.getActiveDirectSipEndpoints(SilentSipService.DIRECT_SIP_PORT)
            delay(2000L)
        }
    }

    val aiDotColor = when (aiState) {
        AiEngineState.DORMANT -> Color.Gray
        AiEngineState.WARMING_UP, AiEngineState.UNLOADING -> AccentAmber
        AiEngineState.READY, AiEngineState.PROCESSING -> AccentGreen
    }

    val sipDotColor = when (sipStatus) {
        is SipStatus.Registered, is SipStatus.DirectListening, is SipStatus.InCall -> AccentGreen
        is SipStatus.Connecting -> AccentAmber
        is SipStatus.Error -> AccentRed
        is SipStatus.Offline -> Color.Gray
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Persisted Crash / Native Load Diagnostics Banner
        lastCrashReport?.let { report ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Last Crash / Native Load Diagnostics",
                        style = MaterialTheme.typography.titleLarge,
                        color = AccentRed
                    )
                    Text(
                        text = report,
                        style = MaterialTheme.typography.labelSmall
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("SilentCall Crash Log", report))
                                Toast.makeText(context, "Diagnostics copied", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Copy Log")
                        }
                        OutlinedButton(
                            onClick = {
                                app.crashDiagnostics.clearReports()
                                lastCrashReport = null
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Dismiss")
                        }
                    }
                }
            }
        }

        // Status Pills Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StatusIndicator(
                label = "AI: ${aiState.label}",
                isActive = aiState == AiEngineState.READY || aiState == AiEngineState.PROCESSING,
                dotColor = aiDotColor,
                modifier = Modifier.weight(1f)
            )
            StatusIndicator(
                label = "SIP: ${sipStatus.label}",
                isActive = sipStatus is SipStatus.Registered ||
                    sipStatus is SipStatus.DirectListening ||
                    sipStatus is SipStatus.InCall,
                dotColor = sipDotColor,
                modifier = Modifier.weight(1f)
            )
        }

        // Permissions Banner if needed
        if (missingPermissions.isNotEmpty()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Runtime Permissions Needed",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = "Missing: ${missingPermissions.joinToString(", ")}",
                        style = MaterialTheme.typography.labelSmall
                    )
                    Button(
                        onClick = onRequestPermissions,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Grant Permissions")
                    }
                }
            }
        }

        // Arm / Disarm Assistant Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Silent Call Screening Guard",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = if (settings.assistantArmed) {
                            "Armed: Pre-warms AI at 0s SIM ring & answers forwarded SIP calls silently."
                        } else {
                            "Disarmed: Incoming calls ring normally without AI screening."
                        },
                        style = MaterialTheme.typography.labelSmall
                    )
                    if (!allModelsReady) {
                        Text(
                            text = "Note: Download AI models first in Models tab.",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentAmber
                        )
                    } else if (!settings.hasValidSipConfig) {
                        Text(
                            text = "Direct-IP mode ready on UDP/TCP :5060 (no SIP account required).",
                            style = MaterialTheme.typography.labelSmall,
                            color = PrimaryCyan
                        )
                    }
                }
                Switch(
                    checked = settings.assistantArmed,
                    onCheckedChange = { armed ->
                        scope.launch {
                            app.settingsRepository.setAssistantArmed(armed)
                            app.callRingObserver.registerIfPermitted()
                            if (armed) {
                                SilentSipService.startService(context)
                            } else {
                                SilentSipService.stopService(context)
                            }
                        }
                    }
                )
            }
        }

        // Live SIP & Call Status Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Live SIP & Call Status",
                    style = MaterialTheme.typography.titleLarge
                )

                val regText = when (val st = sipStatus) {
                    is SipStatus.DirectListening -> "Direct SIP Ready (UDP/TCP :${st.port})"
                    is SipStatus.Registered -> "SIP Registration: Registered (Direct-IP :5060 active)"
                    is SipStatus.Connecting -> "SIP Registration: Registering..."
                    is SipStatus.InCall -> "SIP Active (In Call)"
                    is SipStatus.Error -> "SIP Auth / Network Error: ${st.message}"
                    is SipStatus.Offline -> "SIP Listener: Offline"
                }
                val regColor = when (sipStatus) {
                    is SipStatus.Registered, is SipStatus.DirectListening, is SipStatus.InCall -> AccentGreen
                    is SipStatus.Connecting -> AccentAmber
                    is SipStatus.Error -> AccentRed
                    is SipStatus.Offline -> Color.Gray
                }
                Text(
                    text = regText,
                    style = MaterialTheme.typography.bodyLarge,
                    color = regColor
                )

                val primaryEndpoint = directEndpoints.firstOrNull()
                if (primaryEndpoint != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(MaterialTheme.shapes.small)
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "Direct SIP Ready (${primaryEndpoint.interfaceLabel})",
                                style = MaterialTheme.typography.labelSmall,
                                color = AccentGreen
                            )
                            Text(
                                text = primaryEndpoint.sipUri,
                                style = MaterialTheme.typography.bodyLarge,
                                color = PrimaryCyan
                            )
                        }
                        Button(
                            onClick = {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("Direct SIP URI", primaryEndpoint.sipUri))
                                Toast.makeText(context, "Copied ${primaryEndpoint.sipUri}", Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = null)
                            Text(" Copy URI")
                        }
                    }

                    directEndpoints.drop(1).forEach { extraEndpoint ->
                        Text(
                            text = "${extraEndpoint.interfaceLabel}: ${extraEndpoint.sipUri}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(
                        text = "Direct SIP Ready: Connect Wi-Fi or Tailscale to get IPv4 URI",
                        style = MaterialTheme.typography.labelSmall,
                        color = AccentAmber
                    )
                }

                if (sipStatus is SipStatus.Offline) {
                    OutlinedButton(
                        onClick = { SilentSipService.startService(context) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Start Direct-IP SIP Listener (:5060)")
                    }
                }

                val callStateText = when {
                    activeSipCall.isActive ->
                        "Call State: Active Silent SIP Call (${activeSipCall.callerLabel}) • ${activeSipCall.phase}"
                    isSimRinging ->
                        "Call State: SIM Ringing -> Pre-Warming AI"
                    else ->
                        "Call State: Idle"
                }
                val callStateColor = when {
                    activeSipCall.isActive -> PrimaryCyan
                    isSimRinging -> AccentAmber
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = callStateText,
                    style = MaterialTheme.typography.labelSmall,
                    color = callStateColor
                )

                if (activeSipCall.isActive && activeSipCall.transcript.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        activeSipCall.transcript.forEach { turn ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = turn.speaker,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (turn.speaker == "AI") PrimaryCyan else AccentGreen
                                )
                                Text(
                                    text = turn.text,
                                    style = MaterialTheme.typography.bodyLarge
                                )
                            }
                        }
                    }
                }
            }
        }

        // RAM Telemetry Card
        TelemetryCard(telemetry = telemetry)

        // In-App Voice AI Sandbox Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "In-App Voice AI Sandbox",
                    style = MaterialTheme.typography.titleLarge
                )
                Text(
                    text = sandboxState.statusMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = PrimaryCyan
                )

                if (!allModelsReady) {
                    OutlinedButton(
                        onClick = onNavigateToModels,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Download AI Models (~1.29 GB)")
                    }
                } else if (!sandboxState.isSessionActive) {
                    OutlinedTextField(
                        value = simulatedPhoneNumber,
                        onValueChange = { simulatedPhoneNumber = it },
                        label = { Text("Optional: Caller number to test Contacts lookup") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (sandboxState.isBusy && !sandboxState.isSessionActive) {
                        androidx.compose.material3.LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Button(
                        onClick = { sandboxController.startSandboxSession(simulatedPhoneNumber) },
                        enabled = !sandboxState.isBusy,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Text(
                            if (sandboxState.isBusy) "  Warming AI..." else "  Start Sandbox (Warm AI -> Listen Now)"
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { sandboxController.toggleMicListening() },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (sandboxState.isMicListening) AccentRed else PrimaryCyan
                            )
                        ) {
                            Icon(
                                if (sandboxState.isMicListening) Icons.Filled.MicOff else Icons.Filled.Mic,
                                contentDescription = null
                            )
                            Text(if (sandboxState.isMicListening) " Stop Mic" else " Speak Mic")
                        }

                        Button(
                            onClick = { sandboxController.endAndSummarizeSession() },
                            enabled = !sandboxState.isBusy,
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = AccentGreen)
                        ) {
                            Icon(Icons.Filled.CallEnd, contentDescription = null)
                            Text(" End & Summarize")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = typedCallerLine,
                            onValueChange = { typedCallerLine = it },
                            label = { Text("Simulate caller speech...") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                val text = typedCallerLine
                                typedCallerLine = ""
                                sandboxController.sendTypedCallerLine(text)
                            },
                            enabled = typedCallerLine.isNotBlank() && !sandboxState.isBusy
                        ) {
                            Icon(Icons.Filled.Send, contentDescription = "Send")
                        }
                    }

                    if (sandboxState.partialTranscript.isNotBlank()) {
                        Text(
                            text = "Live STT: ${sandboxState.partialTranscript}",
                            style = MaterialTheme.typography.labelSmall,
                            color = AccentAmber
                        )
                    }

                    if (sandboxState.transcript.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            sandboxState.transcript.forEach { turn ->
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(MaterialTheme.shapes.small)
                                        .background(MaterialTheme.colorScheme.surfaceVariant)
                                        .padding(10.dp)
                                ) {
                                    Text(
                                        text = turn.speaker,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (turn.speaker == "AI") PrimaryCyan else AccentGreen
                                    )
                                    Text(
                                        text = turn.text,
                                        style = MaterialTheme.typography.bodyLarge
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Quick Notification & SIP Setup Actions
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Lock-Screen Notification & Setup",
                    style = MaterialTheme.typography.titleLarge
                )
                Button(
                    onClick = { CallNotificationManager.showTestSummaryNotification(context) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Send Test Call Summary Notification")
                }
                OutlinedButton(
                    onClick = onNavigateToSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Configure SIP Trunk & *61* Call Forwarding")
                }
            }
        }
    }
}
