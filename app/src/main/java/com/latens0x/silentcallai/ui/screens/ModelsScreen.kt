package com.latens0x.silentcallai.ui.screens

import android.os.StatFs
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.models.ModelDownloadWorker
import com.latens0x.silentcallai.models.ModelId
import com.latens0x.silentcallai.models.ModelState
import com.latens0x.silentcallai.models.ModelStatus
import com.latens0x.silentcallai.ui.theme.AccentAmber
import com.latens0x.silentcallai.ui.theme.AccentGreen
import com.latens0x.silentcallai.ui.theme.AccentRed
import com.latens0x.silentcallai.ui.theme.PrimaryCyan
import kotlinx.coroutines.launch

@Composable
fun ModelsScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as SilentCallApplication
    val modelManager = app.modelManager
    val modelStates by modelManager.modelStates.collectAsState()
    val scope = rememberCoroutineScope()

    var showClearDialog by remember { mutableStateOf(false) }
    var verifyBanner by remember { mutableStateOf<String?>(null) }

    val statFs = remember(modelStates) { StatFs(context.filesDir.absolutePath) }
    val availGb = statFs.availableBytes / (1024f * 1024f * 1024f)
    val totalGb = statFs.totalBytes / (1024f * 1024f * 1024f)
    val allReady = ModelId.entries.all { modelStates[it]?.status == ModelStatus.READY }
    val anyDownloading = ModelId.entries.any {
        val st = modelStates[it]?.status
        st == ModelStatus.DOWNLOADING || st == ModelStatus.EXTRACTING || st == ModelStatus.VERIFYING
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "On-Device AI Weights",
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        text = if (allReady) "Ready" else "Setup Needed",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .background(if (allReady) AccentGreen else AccentAmber)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }

                Text(
                    text = "Stored in private internal storage (0 MB active RAM until call ring). Free flash: %.1f GB / %.1f GB".format(
                        availGb,
                        totalGb
                    ),
                    style = MaterialTheme.typography.labelSmall
                )

                verifyBanner?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = PrimaryCyan
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (anyDownloading) {
                                ModelDownloadWorker.cancelAll(context)
                                modelManager.cancelAllDownloads()
                            } else {
                                ModelDownloadWorker.enqueueAll(context)
                            }
                        },
                        enabled = !allReady || anyDownloading,
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (anyDownloading) AccentRed else PrimaryCyan
                        )
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                        Text(if (anyDownloading) " Pause All" else " Download All (~1.29 GB)")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                val results = modelManager.verifyAllModels()
                                val okCount = results.count { it.value }
                                verifyBanner = "Integrity verified: $okCount/${results.size} models valid"
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.Verified, contentDescription = null)
                        Text(" Verify")
                    }
                    OutlinedButton(
                        onClick = { showClearDialog = true },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Filled.Delete, contentDescription = null, tint = AccentRed)
                        Text(" Delete All")
                    }
                }
            }
        }

        ModelId.entries.forEach { id ->
            val state = modelStates[id] ?: ModelState(id)
            ModelItemCard(
                state = state,
                onDownload = { ModelDownloadWorker.enqueueSingle(context, id) },
                onCancel = { modelManager.cancelDownload(id) },
                onDelete = { scope.launch { modelManager.deleteModel(id) } }
            )
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Delete all downloaded AI weights?") },
            text = { Text("This frees ~1.29 GB from internal storage. You will need to re-download before screening calls.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        scope.launch {
                            ModelDownloadWorker.cancelAll(context)
                            modelManager.deleteAllModels()
                        }
                    }
                ) {
                    Text("Delete", color = AccentRed)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun ModelItemCard(
    state: ModelState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val badgeColor = when (state.status) {
        ModelStatus.READY -> AccentGreen
        ModelStatus.DOWNLOADING, ModelStatus.EXTRACTING, ModelStatus.VERIFYING -> PrimaryCyan
        ModelStatus.FAILED -> AccentRed
        ModelStatus.MISSING -> Color.Gray
    }

    val downloadedMb = state.bytesDownloaded / (1024f * 1024f)
    val totalMb = state.totalBytes / (1024f * 1024f)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = state.id.displayName,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = state.status.name,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White,
                    modifier = Modifier
                        .clip(MaterialTheme.shapes.small)
                        .background(badgeColor)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }

            Text(
                text = state.id.subtitle,
                style = MaterialTheme.typography.labelSmall
            )

            LinearProgressIndicator(
                progress = { state.progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
                color = badgeColor,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val sizeLabel = when (state.status) {
                    ModelStatus.READY -> "%.1f MB on disk".format(state.diskSizeMb) +
                        (state.sha256Short?.let { " • SHA $it" } ?: "")
                    ModelStatus.EXTRACTING -> "Extracting tar.bz2..."
                    ModelStatus.VERIFYING -> "Verifying integrity..."
                    else -> "%.1f MB / %.1f MB".format(downloadedMb, totalMb)
                }
                Text(
                    text = sizeLabel,
                    style = MaterialTheme.typography.labelSmall
                )
            }

            state.errorMessage?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.labelSmall,
                    color = AccentRed
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (state.status) {
                    ModelStatus.READY -> {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = AccentGreen)
                            Text("Verified on disk", style = MaterialTheme.typography.labelSmall, color = AccentGreen)
                        }
                        IconButton(onClick = onDelete) {
                            Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = AccentRed)
                        }
                    }
                    ModelStatus.DOWNLOADING, ModelStatus.EXTRACTING, ModelStatus.VERIFYING -> {
                        OutlinedButton(
                            onClick = onCancel,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Pause / Cancel")
                        }
                    }
                    ModelStatus.MISSING, ModelStatus.FAILED -> {
                        Button(
                            onClick = onDownload,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Filled.Download, contentDescription = null)
                            Text(if (state.bytesDownloaded > 0L) " Resume" else " Download")
                        }
                        if (state.bytesDownloaded > 0L) {
                            IconButton(onClick = onDelete) {
                                Icon(Icons.Filled.Delete, contentDescription = "Clear partial", tint = AccentRed)
                            }
                        }
                    }
                }
            }
        }
    }
}
