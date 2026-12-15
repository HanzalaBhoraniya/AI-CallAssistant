package com.latens0x.silentcallai.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.latens0x.silentcallai.telemetry.TelemetryState
import com.latens0x.silentcallai.ui.theme.AccentGreen
import com.latens0x.silentcallai.ui.theme.PrimaryCyan

@Composable
fun TelemetryCard(
    telemetry: TelemetryState,
    modifier: Modifier = Modifier
) {
    val totalGb = telemetry.totalRamMb / 1024f
    val availGb = telemetry.availableRamMb / 1024f

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "POCO M6 5G RAM & Storage Telemetry",
                style = MaterialTheme.typography.titleLarge
            )

            LinearProgressIndicator(
                progress = { (telemetry.ramUsagePercent / 100f).coerceIn(0f, 1f) },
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
                    text = "Avail: %.2f GB / %.2f GB".format(availGb, totalGb),
                    style = MaterialTheme.typography.bodyLarge
                )
                Text(
                    text = "%.1f%% used".format(telemetry.ramUsagePercent),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Active AI RAM: ${telemetry.activeAiRamMb} MB",
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (telemetry.isAiWarm) PrimaryCyan else AccentGreen
                    )
                    Text(
                        text = "App PSS: ${telemetry.appPssMb} MB (Native ${telemetry.appNativePssMb} • Dalvik ${telemetry.appJavaPssMb})",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            Text(
                text = "Internal Storage Free: %.1f GB / %.1f GB".format(
                    telemetry.availableStorageGb,
                    telemetry.totalStorageGb
                ),
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}
