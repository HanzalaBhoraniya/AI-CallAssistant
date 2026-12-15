package com.latens0x.silentcallai.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.content.ContextCompat
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.latens0x.silentcallai.core.AppConstants
import com.latens0x.silentcallai.core.SilentCallApplication
import com.latens0x.silentcallai.ui.screens.CallLogsScreen
import com.latens0x.silentcallai.ui.screens.DashboardScreen
import com.latens0x.silentcallai.ui.screens.ModelsScreen
import com.latens0x.silentcallai.ui.screens.SettingsScreen
import com.latens0x.silentcallai.ui.theme.SilentCallAITheme

private enum class MainTab(
    val route: String,
    val title: String,
    val icon: ImageVector
) {
    DASHBOARD("dashboard", "Dashboard", Icons.Filled.Dashboard),
    LOGS("logs", "Call Logs", Icons.Filled.Call),
    MODELS("models", "Models", Icons.Filled.Memory),
    SETTINGS("settings", "Settings", Icons.Filled.Settings)
}

class MainActivity : ComponentActivity() {

    private var missingPermissionsState by mutableStateOf<List<String>>(emptyList())
    private var deepLinkTabState by mutableStateOf<String?>(null)
    private var deepLinkCallIdState by mutableStateOf<Long?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissions()
        (application as SilentCallApplication).callRingObserver.registerIfPermitted()
    }

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshPermissions()
        handleIntentExtras(intent)

        setContent {
            SilentCallAITheme {
                val navController = rememberNavController()
                val backStackEntry by navController.currentBackStackEntryAsState()
                val currentRoute = backStackEntry?.destination?.route ?: MainTab.DASHBOARD.route

                LaunchedEffect(deepLinkTabState) {
                    val targetDeepLinkTab = deepLinkTabState
                    if (targetDeepLinkTab == MainTab.LOGS.route && currentRoute != MainTab.LOGS.route) {
                        navController.navigate(MainTab.LOGS.route) {
                            popUpTo(navController.graph.startDestinationId) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                        deepLinkTabState = null
                    }
                }

                Scaffold(
                    topBar = {
                        TopAppBar(
                            title = { Text("SilentCall AI") },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = MaterialTheme.colorScheme.surface,
                                titleContentColor = MaterialTheme.colorScheme.onSurface
                            )
                        )
                    },
                    bottomBar = {
                        NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                            MainTab.entries.forEach { tab ->
                                NavigationBarItem(
                                    selected = currentRoute == tab.route,
                                    onClick = {
                                        navController.navigate(tab.route) {
                                            popUpTo(navController.graph.startDestinationId) {
                                                saveState = true
                                            }
                                            launchSingleTop = true
                                            restoreState = true
                                        }
                                    },
                                    icon = { Icon(tab.icon, contentDescription = tab.title) },
                                    label = { Text(tab.title) }
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    NavHost(
                        navController = navController,
                        startDestination = MainTab.DASHBOARD.route,
                        modifier = Modifier.padding(innerPadding)
                    ) {
                        composable(MainTab.DASHBOARD.route) {
                            DashboardScreen(
                                missingPermissions = missingPermissionsState,
                                onRequestPermissions = { requestMissingPermissions() },
                                onNavigateToModels = {
                                    navController.navigate(MainTab.MODELS.route) {
                                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                },
                                onNavigateToSettings = {
                                    navController.navigate(MainTab.SETTINGS.route) {
                                        popUpTo(navController.graph.startDestinationId) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            )
                        }
                        composable(MainTab.LOGS.route) {
                            CallLogsScreen(highlightedCallId = deepLinkCallIdState)
                        }
                        composable(MainTab.MODELS.route) {
                            ModelsScreen()
                        }
                        composable(MainTab.SETTINGS.route) {
                            SettingsScreen()
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentExtras(intent)
    }

    private fun handleIntentExtras(intent: Intent?) {
        val tab = intent?.getStringExtra(AppConstants.EXTRA_NAV_TAB)
        val callId = intent?.getLongExtra(AppConstants.EXTRA_CALL_ID, -1L) ?: -1L
        if (!tab.isNullOrBlank()) {
            deepLinkTabState = tab
        }
        if (callId > 0L) {
            deepLinkCallIdState = callId
        }
    }

    private fun requiredPermissions(): List<String> = buildList {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            add(Manifest.permission.POST_NOTIFICATIONS)
        }
        add(Manifest.permission.READ_PHONE_STATE)
        add(Manifest.permission.READ_CALL_LOG)
        add(Manifest.permission.READ_CONTACTS)
        add(Manifest.permission.RECORD_AUDIO)
    }

    private fun refreshPermissions() {
        val missing = requiredPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
        missingPermissionsState = missing.map { it.substringAfterLast('.') }
    }

    private fun requestMissingPermissions() {
        val toRequest = requiredPermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (toRequest.isNotEmpty()) {
            permissionLauncher.launch(toRequest.toTypedArray())
        }
    }
}
