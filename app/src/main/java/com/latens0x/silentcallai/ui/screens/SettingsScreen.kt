package com.latens0x.silentcallai.ui.screens

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.latens0x.silentcallai.core.AssistantSettings
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.core.SipTransportOption
import com.latens0x.silentcallai.sip.SilentSipService
import com.latens0x.silentcallai.ui.theme.AccentRed
import com.latens0x.silentcallai.ui.theme.PrimaryCyan
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val app = context.applicationContext as SilentCallApplication
    val scope = rememberCoroutineScope()

    val savedSettings by app.settingsRepository.settingsFlow.collectAsState(initial = AssistantSettings())
    val sipStatus by SilentSipService.sipStatus.collectAsState()

    var domain by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passwordVisible by remember { mutableStateOf(false) }
    var transport by remember { mutableStateOf(SipTransportOption.TLS) }

    var ownerName by remember { mutableStateOf("") }
    var greeting by remember { mutableStateOf("") }
    var maxDurationSec by remember { mutableFloatStateOf(90f) }

    var forwardingNumber by remember { mutableStateOf("") }

    LaunchedEffect(savedSettings) {
        if (domain.isEmpty() && savedSettings.sipDomain.isNotEmpty()) domain = savedSettings.sipDomain
        if (username.isEmpty() && savedSettings.sipUsername.isNotEmpty()) username = savedSettings.sipUsername
        if (password.isEmpty() && savedSettings.sipPassword.isNotEmpty()) password = savedSettings.sipPassword
        transport = savedSettings.sipTransport
        if (ownerName.isEmpty()) ownerName = savedSettings.ownerName
        if (greeting.isEmpty()) greeting = savedSettings.customGreeting
        maxDurationSec = savedSettings.maxCallDurationSec.toFloat()
        if (forwardingNumber.isEmpty() && savedSettings.forwardingNumber.isNotEmpty()) {
            forwardingNumber = savedSettings.forwardingNumber
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // 1. SIP Account Config
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Headless SIP Trunk Configuration", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "Status: ${sipStatus.label}",
                    style = MaterialTheme.typography.labelSmall,
                    color = PrimaryCyan
                )

                OutlinedTextField(
                    value = domain,
                    onValueChange = { domain = it },
                    label = { Text("SIP Domain (e.g. sip.provider.com)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    label = { Text("SIP Username / Extension") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("SIP Password") },
                    singleLine = true,
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { passwordVisible = !passwordVisible }) {
                            Icon(
                                if (passwordVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                contentDescription = "Toggle password"
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SipTransportOption.entries.forEach { option ->
                        FilterChip(
                            selected = transport == option,
                            onClick = { transport = option },
                            label = { Text(option.label) }
                        )
                    }
                }

                Button(
                    onClick = {
                        scope.launch {
                            app.settingsRepository.updateSipConfig(domain, username, password, transport)
                            SilentSipService.refreshRegistration(context)
                            Toast.makeText(context, "SIP config saved & testing registration", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save & Test SIP Registration")
                }
            }
        }

        // 2. Assistant Persona
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Assistant Persona", style = MaterialTheme.typography.titleLarge)

                OutlinedTextField(
                    value = ownerName,
                    onValueChange = { ownerName = it },
                    label = { Text("Owner Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = greeting,
                    onValueChange = { greeting = it },
                    label = { Text("Custom Greeting (%OWNER% inserts your name)") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = "Max Call Duration: ${maxDurationSec.toInt()} seconds",
                    style = MaterialTheme.typography.bodyLarge
                )
                Slider(
                    value = maxDurationSec,
                    onValueChange = { maxDurationSec = it },
                    valueRange = 30f..240f,
                    steps = 6
                )

                Button(
                    onClick = {
                        scope.launch {
                            app.settingsRepository.updatePersonaConfig(
                                ownerName = ownerName,
                                customGreeting = greeting,
                                maxCallDurationSec = maxDurationSec.toInt()
                            )
                            Toast.makeText(context, "Persona settings saved", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Save Persona")
                }
            }
        }

        // 3. Carrier Call Forwarding Helper (*61*)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Carrier Conditional Call Forwarding (*61*)", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "Forwards unanswered cellular calls after 20 seconds to your virtual DID -> SIP trunk.",
                    style = MaterialTheme.typography.labelSmall
                )

                OutlinedTextField(
                    value = forwardingNumber,
                    onValueChange = { forwardingNumber = it },
                    label = { Text("Virtual DID Number (e.g. +91... or +1...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Button(
                    onClick = {
                        val cleaned = forwardingNumber.trim()
                        if (cleaned.isEmpty()) {
                            Toast.makeText(context, "Enter your virtual DID number first", Toast.LENGTH_SHORT).show()
                            return@Button
                        }
                        scope.launch { app.settingsRepository.updateForwardingNumber(cleaned) }
                        val dialCode = "*61*$cleaned*11*20#"
                        val uri = Uri.parse("tel:${Uri.encode(dialCode)}")
                        context.startActivity(Intent(Intent.ACTION_DIAL, uri))
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Enable 20s Forwarding (*61*<NUM>*11*20#)")
                }

                OutlinedButton(
                    onClick = {
                        val uri = Uri.parse("tel:${Uri.encode("##61#")}")
                        context.startActivity(Intent(Intent.ACTION_DIAL, uri))
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = AccentRed)
                ) {
                    Text("Disable Unanswered Forwarding (##61#)")
                }
            }
        }

        // 4. HyperOS Background Survival
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("HyperOS Background Survival (POCO M6 5G)", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = "Disable MIUI/HyperOS battery restrictions and enable Autostart so SIP & 0s ring pre-warming stay alive.",
                    style = MaterialTheme.typography.labelSmall
                )

                Button(
                    onClick = {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        runCatching { context.startActivity(intent) }.onFailure {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Disable Battery Optimization")
                }

                OutlinedButton(
                    onClick = {
                        val miuiAutostart = Intent().apply {
                            component = ComponentName(
                                "com.miui.securitycenter",
                                "com.miui.permcenter.autostart.AutoStartManagementActivity"
                            )
                        }
                        runCatching { context.startActivity(miuiAutostart) }.onFailure {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                }
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open POCO / HyperOS Autostart Settings")
                }
            }
        }
    }
}
