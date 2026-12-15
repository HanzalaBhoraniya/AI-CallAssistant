package com.latens0x.silentcallai.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.data.CallRecordEntity
import com.latens0x.silentcallai.data.ChatTurn
import com.latens0x.silentcallai.ui.theme.AccentGreen
import com.latens0x.silentcallai.ui.theme.AccentRed
import com.latens0x.silentcallai.ui.theme.PrimaryCyan
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun CallLogsScreen(highlightedCallId: Long? = null) {
    val context = LocalContext.current
    val app = context.applicationContext as SilentCallApplication
    val dao = app.database.callDao()
    val scope = rememberCoroutineScope()
    val json = remember { Json { ignoreUnknownKeys = true } }

    var searchQuery by remember { mutableStateOf("") }
    val callsFlow = remember(searchQuery) {
        if (searchQuery.isBlank()) dao.observeAllCalls() else dao.searchCalls(searchQuery.trim())
    }
    val calls by callsFlow.collectAsState(initial = emptyList())
    var expandedId by remember { mutableStateOf(highlightedCallId) }

    LaunchedEffect(highlightedCallId) {
        if (highlightedCallId != null && highlightedCallId > 0L) {
            expandedId = highlightedCallId
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            label = { Text("Search caller, urgency, or transcript") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        if (calls.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (searchQuery.isBlank()) {
                        "No screened calls yet. Run the Voice AI Sandbox on Dashboard or arm SIP screening."
                    } else {
                        "No call logs matching \"$searchQuery\""
                    },
                    style = MaterialTheme.typography.bodyLarge
                )
            }
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(calls, key = { it.id }) { record ->
                    CallLogCard(
                        record = record,
                        isExpanded = expandedId == record.id,
                        json = json,
                        onToggleExpand = {
                            expandedId = if (expandedId == record.id) null else record.id
                        },
                        onCallBack = {
                            val dialUri = if (record.callerNumber.startsWith("+") || record.callerNumber.any { it.isDigit() }) {
                                Uri.parse("tel:${record.callerNumber}")
                            } else {
                                Uri.parse("tel:")
                            }
                            context.startActivity(Intent(Intent.ACTION_DIAL, dialUri))
                        },
                        onCopy = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(
                                ClipData.newPlainText(
                                    "SilentCall Summary",
                                    "[${record.urgency}] ${record.callerName} (${record.callerNumber}): ${record.summary}"
                                )
                            )
                            Toast.makeText(context, "Copied summary", Toast.LENGTH_SHORT).show()
                        },
                        onDelete = {
                            scope.launch { dao.deleteCallById(record.id) }
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun CallLogCard(
    record: CallRecordEntity,
    isExpanded: Boolean,
    json: Json,
    onToggleExpand: () -> Unit,
    onCallBack: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit
) {
    val urgencyColor = when (record.urgency.uppercase()) {
        "URGENT" -> AccentRed
        "SPAM" -> Color.Gray
        else -> PrimaryCyan
    }
    val dateStr = remember(record.timestampMs) {
        SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()).format(Date(record.timestampMs))
    }
    val turns = remember(record.transcriptJson) {
        runCatching { json.decodeFromString<List<ChatTurn>>(record.transcriptJson) }
            .getOrDefault(emptyList())
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onToggleExpand() },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = record.urgency,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                        modifier = Modifier
                            .clip(MaterialTheme.shapes.small)
                            .background(urgencyColor)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                    Text(
                        text = record.sourceType,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "$dateStr • ${record.durationSeconds}s",
                        style = MaterialTheme.typography.labelSmall
                    )
                    Icon(
                        if (isExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null
                    )
                }
            }

            Text(
                text = record.callerName,
                style = MaterialTheme.typography.titleLarge
            )
            if (record.callerNumber.isNotBlank() && record.callerNumber != record.callerName) {
                Text(
                    text = record.callerNumber,
                    style = MaterialTheme.typography.labelSmall,
                    color = PrimaryCyan
                )
            }
            Text(
                text = record.summary,
                style = MaterialTheme.typography.bodyLarge
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onCallBack,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Call, contentDescription = null)
                    Text(" Call Back")
                }
                OutlinedButton(onClick = onCopy) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = "Copy")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Filled.Delete, contentDescription = "Delete", tint = AccentRed)
                }
            }

            if (isExpanded && turns.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)
                Text(
                    text = "Full Transcript",
                    style = MaterialTheme.typography.labelSmall,
                    color = PrimaryCyan
                )
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    turns.forEach { turn ->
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
}
