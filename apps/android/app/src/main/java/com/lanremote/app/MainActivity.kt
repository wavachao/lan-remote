package com.lanremote.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.lanremote.app.controller.ControllerSession
import com.lanremote.app.host.HostPreferences
import com.lanremote.app.host.HostService
import com.lanremote.app.host.RemoteAccessibilityService
import com.lanremote.app.net.DiscoveryScanner
import com.lanremote.app.net.LanUtils
import com.lanremote.app.proto.RcProtoConstants
import com.lanremote.app.ui.AppIcons
import com.lanremote.app.ui.ConnectionsScreen
import com.lanremote.app.ui.HomeDevicesScreen
import com.lanremote.app.ui.HostControlScreen
import com.lanremote.app.ui.HostPermissionsStatus
import com.lanremote.app.ui.RemoteControlScreen
import com.lanremote.app.ui.theme.LanRemoteTheme

class MainActivity : ComponentActivity() {

    private lateinit var controllerSession: ControllerSession
    private var discoveryScanner: DiscoveryScanner? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var selectedTab by mutableIntStateOf(0)
    private var inRemoteControl by mutableStateOf(false)

    private var pendingHostPort = RcProtoConstants.DEFAULT_TCP_PORT
    private var pendingHostPin = ""
    private var pendingHostTls = true
    private var autoStartOnBoot by mutableStateOf(false)
    private var permissionsStatus by mutableStateOf(HostPermissionsStatus())

    private var grantAllWizardActive = false
    private var wizardTriedRuntime = false
    private var wizardTriedBattery = false
    private var wizardTriedProjection = false

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionsStatus()
        if (grantAllWizardActive) {
            mainHandler.post { runNextGrantAllStep() }
        }
    }

    private val batteryOptLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        refreshPermissionsStatus()
        if (grantAllWizardActive) {
            mainHandler.post { runNextGrantAllStep() }
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            if (HostService.state.value.isRunning) {
                ContextCompat.startForegroundService(
                    this,
                    HostService.attachProjectionIntent(this, result.resultCode, result.data!!)
                )
            } else {
                val pin = pendingHostPin.ifBlank { HostPreferences.getOrCreatePin(this) }
                HostPreferences.saveConfig(this, pendingHostPort, pin, pendingHostTls)
                ContextCompat.startForegroundService(
                    this,
                    HostService.startIntent(
                        context = this,
                        port = pendingHostPort,
                        pin = pin,
                        useTls = pendingHostTls,
                        projectionResultCode = result.resultCode,
                        projectionData = result.data
                    )
                )
            }
        }
        refreshPermissionsStatus()
        if (grantAllWizardActive) {
            mainHandler.postDelayed({ runNextGrantAllStep() }, 250L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as LanRemoteApp
        pendingHostPort = HostPreferences.getPort(this)
        pendingHostPin = HostPreferences.getOrCreatePin(this)
        pendingHostTls = HostPreferences.getUseTls(this)
        autoStartOnBoot = HostPreferences.isAutoStartOnBoot(this)
        refreshPermissionsStatus()

        controllerSession = ControllerSession(this)
        discoveryScanner = DiscoveryScanner(
            listenPort = RcProtoConstants.DEFAULT_DISCOVERY_PORT,
            localDeviceId = app.deviceId
        )

        handleAutomationIntent(intent)

        setContent {
            LanRemoteTheme {
                val discoveredPeers by discoveryScanner!!.peers.collectAsState()
                val savedDevices by app.connectionHistoryStore.devices.collectAsState()
                val hostState by HostService.state.collectAsState()
                val accessibilityEnabled by RemoteAccessibilityService.isConnected.collectAsState()
                val telemetry by controllerSession.telemetry.collectAsState()

                if (inRemoteControl) {
                    RemoteControlScreen(
                        session = controllerSession,
                        telemetry = telemetry,
                        onDisconnect = {
                            controllerSession.disconnect()
                            inRemoteControl = false
                        }
                    )
                } else {
                    Scaffold(
                        containerColor = MaterialTheme.colorScheme.background,
                        bottomBar = {
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surface,
                                tonalElevation = 0.dp
                            ) {
                                val navColors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer,
                                    unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 0,
                                    onClick = { selectedTab = 0 },
                                    colors = navColors,
                                    icon = {
                                        Icon(
                                            imageVector = AppIcons.Devices,
                                            contentDescription = null,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_connections)) }
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 1,
                                    onClick = { selectedTab = 1 },
                                    colors = navColors,
                                    icon = {
                                        Icon(
                                            imageVector = AppIcons.Radar,
                                            contentDescription = null,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_discover)) }
                                )
                                NavigationBarItem(
                                    selected = selectedTab == 2,
                                    onClick = { selectedTab = 2 },
                                    colors = navColors,
                                    icon = {
                                        Icon(
                                            imageVector = AppIcons.HostCast,
                                            contentDescription = null,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    },
                                    label = { Text(stringResource(R.string.nav_host)) }
                                )
                            }
                        }
                    ) { padding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(padding)
                        ) {
                            when (selectedTab) {
                                0 -> ConnectionsScreen(
                                    savedDevices = savedDevices,
                                    discoveredPeers = discoveredPeers,
                                    localIp = LanUtils.getLocalIpv4Address(),
                                    onConnect = { host, port, pin, useTls, expectedFp ->
                                        inRemoteControl = true
                                        controllerSession.connect(
                                            host = host,
                                            port = port,
                                            pin = pin,
                                            useTls = useTls,
                                            expectedFingerprint = expectedFp
                                        )
                                    },
                                    onSaveDevice = { id, alias, host, port, pin, useTls ->
                                        app.connectionHistoryStore.upsertManual(
                                            id = id,
                                            alias = alias,
                                            host = host,
                                            port = port,
                                            pin = pin,
                                            useTls = useTls
                                        )
                                    },
                                    onTogglePin = { id ->
                                        app.connectionHistoryStore.togglePin(id)
                                    },
                                    onDeleteDevice = { id ->
                                        app.connectionHistoryStore.delete(id)
                                    },
                                    onGoToDiscover = { selectedTab = 1 }
                                )
                                1 -> HomeDevicesScreen(
                                    discoveredPeers = discoveredPeers,
                                    savedDevices = savedDevices,
                                    localIp = LanUtils.getLocalIpv4Address(),
                                    onConnect = { host, port, pin, useTls, expectedFp ->
                                        inRemoteControl = true
                                        controllerSession.connect(
                                            host = host,
                                            port = port,
                                            pin = pin,
                                            useTls = useTls,
                                            expectedFingerprint = expectedFp
                                        )
                                    }
                                )
                                2 -> HostControlScreen(
                                    hostState = hostState,
                                    initialPort = pendingHostPort,
                                    initialPin = pendingHostPin,
                                    initialUseTls = pendingHostTls,
                                    autoStartOnBoot = autoStartOnBoot,
                                    accessibilityEnabled = accessibilityEnabled,
                                    permissionsStatus = permissionsStatus,
                                    deviceFingerprint = app.identity.fingerprint,
                                    localIp = LanUtils.getLocalIpv4Address(),
                                    onToggleAutoStartOnBoot = { enabled ->
                                        autoStartOnBoot = enabled
                                        HostPreferences.setAutoStartOnBoot(this@MainActivity, enabled)
                                    },
                                    onStartHost = { port, pin, useTls ->
                                        pendingHostPort = port
                                        pendingHostPin = pin
                                        pendingHostTls = useTls
                                        HostPreferences.saveConfig(this@MainActivity, port, pin, useTls)
                                        ContextCompat.startForegroundService(
                                            this@MainActivity,
                                            HostService.startIntent(
                                                context = this@MainActivity,
                                                port = port,
                                                pin = pin,
                                                useTls = useTls
                                            )
                                        )
                                        if (!HostService.state.value.hasMediaProjection) {
                                            requestMediaProjection()
                                        }
                                    },
                                    onStopHost = {
                                        startService(HostService.stopIntent(this@MainActivity))
                                    },
                                    onGrantAllPermissions = {
                                        startGrantAllPermissionsWizard()
                                    },
                                    onRequestMediaProjection = {
                                        requestMediaProjection()
                                    },
                                    onRequestBatteryExemption = {
                                        requestBatteryOptimizationExemption()
                                    },
                                    onRequestAllFilesAccess = {
                                        requestAllFilesAccessPermission()
                                    },
                                    onOpenAccessibilitySettings = {
                                        openAccessibilitySettings()
                                    },
                                    onOpenAppDetailsSettings = {
                                        openAppDetailsSettings()
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionsStatus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutomationIntent(intent)
    }

    private fun requiredRuntimePermissions(): List<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list
    }

    private fun missingRuntimePermissions(): List<String> =
        requiredRuntimePermissions().filter { perm ->
            ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED
        }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshPermissionsStatus() {
        val notifGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val audioGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        val storageGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        permissionsStatus = HostPermissionsStatus(
            notificationsGranted = notifGranted,
            audioGranted = audioGranted,
            batteryOptIgnored = isIgnoringBatteryOptimizations(),
            storageGranted = storageGranted
        )
    }

    private fun startGrantAllPermissionsWizard() {
        grantAllWizardActive = true
        wizardTriedRuntime = false
        wizardTriedBattery = false
        wizardTriedProjection = false
        refreshPermissionsStatus()
        runNextGrantAllStep()
    }

    private fun runNextGrantAllStep() {
        if (!grantAllWizardActive) return
        refreshPermissionsStatus()

        val missingRuntime = missingRuntimePermissions()
        if (!wizardTriedRuntime && missingRuntime.isNotEmpty()) {
            wizardTriedRuntime = true
            runtimePermissionsLauncher.launch(missingRuntime.toTypedArray())
            return
        }

        if (!wizardTriedBattery && !isIgnoringBatteryOptimizations()) {
            wizardTriedBattery = true
            requestBatteryOptimizationExemption()
            return
        }

        if (!wizardTriedProjection && !HostService.state.value.hasMediaProjection) {
            wizardTriedProjection = true
            requestMediaProjection()
            return
        }

        grantAllWizardActive = false
        if (!RemoteAccessibilityService.isConnected.value) {
            Toast.makeText(
                this,
                getString(R.string.toast_enable_accessibility),
                Toast.LENGTH_LONG
            ).show()
            openAccessibilitySettings()
        } else {
            Toast.makeText(this, getString(R.string.toast_all_permissions_ready), Toast.LENGTH_SHORT).show()
        }
    }

    private fun requestMediaProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        runCatching {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            batteryOptLauncher.launch(intent)
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun requestAllFilesAccessPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            }.onFailure {
                runCatching {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        } else {
            openAppDetailsSettings()
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
    }

    private fun openAppDetailsSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }
    }

    private fun handleAutomationIntent(intent: Intent?) {
        if (intent == null) return

        val autoStartHost = intent.getBooleanExtra("auto_start_host", false)
        val autoRequestProjection = intent.getBooleanExtra("auto_request_projection", false)
        val enableBootAutostart = intent.hasExtra("enable_boot_autostart")
        val autoConnectHost = intent.getStringExtra("auto_connect_host")

        if (enableBootAutostart) {
            val enabled = intent.getBooleanExtra("enable_boot_autostart", true)
            autoStartOnBoot = enabled
            HostPreferences.setAutoStartOnBoot(this, enabled)
        }

        if (autoStartHost) {
            val hostPort = intent.getIntExtra("host_port", HostPreferences.getPort(this))
            val hostPin = intent.getStringExtra("host_pin")?.takeIf { it.isNotBlank() }
                ?: HostPreferences.getOrCreatePin(this)
            val hostTls = intent.getBooleanExtra("host_tls", true)
            pendingHostPort = hostPort
            pendingHostPin = hostPin
            pendingHostTls = hostTls
            HostPreferences.saveConfig(this, hostPort, hostPin, hostTls)
            Log.i("RC_APP", "RC_APP: INTENT_AUTO_START_HOST port=$hostPort tls=$hostTls")
            ContextCompat.startForegroundService(
                this,
                HostService.startIntent(this, port = hostPort, pin = hostPin, useTls = hostTls)
            )
            if (autoConnectHost.isNullOrBlank()) {
                selectedTab = 2
            }
            if (autoRequestProjection && !HostService.state.value.hasMediaProjection) {
                mainHandler.postDelayed({ requestMediaProjection() }, 400L)
            }
        }

        if (!autoConnectHost.isNullOrBlank()) {
            val port = intent.getIntExtra("auto_connect_port", RcProtoConstants.DEFAULT_TCP_PORT)
            val pin = intent.getStringExtra("auto_connect_pin").orEmpty()
            val useTls = intent.getBooleanExtra("auto_connect_tls", true)
            val adbToken = intent.getStringExtra("auto_connect_adb_token")
            inRemoteControl = true
            val delayMs = if (autoStartHost) 700L else 50L
            Log.i("RC_APP", "RC_APP: INTENT_AUTO_CONNECT host=$autoConnectHost port=$port tls=$useTls")
            mainHandler.postDelayed({
                controllerSession.connect(
                    host = autoConnectHost.trim(),
                    port = port,
                    pin = pin,
                    useTls = useTls,
                    adbToken = adbToken
                )
            }, delayMs)
        }
    }

    override fun onDestroy() {
        discoveryScanner?.close()
        discoveryScanner = null
        controllerSession.close()
        super.onDestroy()
    }
}
