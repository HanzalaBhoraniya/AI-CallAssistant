package com.latens0x.silentcallai.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ContextCompat
import androidx.compose.ui.unit.dp
import com.latens0x.silentcallai.notifications.CallNotificationManager
import com.latens0x.silentcallai.telemetry.MemoryMonitor
import com.latens0x.silentcallai.telemetry.TelemetryState
import com.latens0x.silentcallai.ui.components.StatusIndicator
import com.latens0x.silentcallai.ui.components.TelemetryCard
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DashboardScreen(
    onRequestNotificationPermission: () -> Unit,
    hasNotificationPermission: Boolean
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var telemetry by remember { mutableStateOf(MemoryMonitor.getMemoryStats(context)) }

    // Poll memory stats every 2 seconds
    LaunchedEffect(Unit) {
        while (true) {
            telemetry = MemoryMonitor.getMemoryStats(context)
            delay(2000L)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("SilentCall AI (POCO M6 5G)") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Status Pills Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StatusIndicator(
                    label = "AI Engine: Dormant (0 MB)",
                    isActive = false,
                    modifier = Modifier.weight(1f)
                )
                StatusIndicator(
                    label = "SIP Service: Ready",
                    isActive = true,
                    modifier = Modifier.weight(1f)
                )
            }

            // RAM Telemetry Card
            TelemetryCard(telemetry = telemetry)

            // Notification Test Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Call Summary Notification Test",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = "Trigger a high-priority BigTextStyle notification with an actionable 'Call Back' button simulating an unanswered screened call.",
                        style = MaterialTheme.typography.bodyLarge
                    )

                    if (!hasNotificationPermission) {
                        Button(
                            onClick = onRequestNotificationPermission,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Grant Notification Permission")
                        }
                    }

                    Button(
                        onClick = {
                            CallNotificationManager.showTestSummaryNotification(context)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Text("Send Test Summary Notification")
                    }
                }
            }

            // System Information Card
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
                        text = "Device Constraints & Target",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = "• Device: POCO M6 5G (Dimensity 6100+, 6GB RAM)\n" +
                                "• Architecture: arm64-v8a (NEON optimized)\n" +
                                "• Conditional Call Forwarding: *61*\n" +
                                "• Zero Audio Leak: Headless SIP PCM Buffer Routing",
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
        }
    }
}
