package com.latens0x.silentcallai.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.latens0x.silentcallai.telemetry.TelemetryState

@Composable
fun TelemetryCard(
    telemetry: TelemetryState,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Device & App RAM Telemetry",
                style = MaterialTheme.typography.titleLarge
            )

            LinearProgressIndicator(
                progress = { telemetry.ramUsagePercent / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Used: ${telemetry.usedRamMb} MB / ${telemetry.totalRamMb} MB",
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = "%.1f%%".format(telemetry.ramUsagePercent),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "App PSS Memory: ${telemetry.appPssMb} MB",
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = "• Native PSS: ${telemetry.appNativePssMb} MB",
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    text = "• Java Dalvik PSS: ${telemetry.appJavaPssMb} MB",
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}
