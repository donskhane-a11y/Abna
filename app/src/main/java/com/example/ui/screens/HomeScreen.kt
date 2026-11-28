package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material.icons.filled.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.model.AutoDisconnectState
import com.example.model.DirectTransport
import com.example.model.ProxyConfig
import com.example.model.SharingMode
import com.example.model.ShizukuState
import com.example.model.WifiDirectState
import com.example.ui.theme.MyApplicationTheme
import com.example.util.NetworkUtils
import com.example.util.WifiDirectManager
import com.example.viewmodel.VpnShareViewModel
import kotlinx.coroutines.delay

// Rock-solid default fixed Wi-Fi Direct proxy parameters
const val FIXED_DEFAULT_IP = "192.168.49.1"
const val FIXED_DEFAULT_PORT = 8282

/**
 * Clean Single-Page Home Screen
 * - Centered Circular Cyber Connect Button + Settings button
 * - Checks Wi-Fi state when Connect is tapped and shows in-app alert + Connect Wi-Fi button if disconnected
 * - Broadcasts Wi-Fi Direct group & runs proxy at 192.168.49.1:8282
 */
@Composable
fun HomeScreen(
    viewModel: VpnShareViewModel,
    modifier: Modifier = Modifier,
    onShowConnectInterstitial: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val sharingMode by viewModel.sharingMode.collectAsState()
    val serverState by viewModel.serverState.collectAsState()
    val proxyConfig by viewModel.proxyConfig.collectAsState()
    val wifiDirectState by viewModel.wifiDirectState.collectAsState()
    val shizukuState by viewModel.shizukuState.collectAsState()
    val autoDisconnectState by viewModel.autoDisconnectState.collectAsState()

    var showSettingsDialog by remember { mutableStateOf(false) }
    var showWifiDisconnectedAlert by remember { mutableStateOf(false) }
    var autoConnectWhenWifiReady by remember { mutableStateOf(false) }

    val wifiPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val granted = results[NetworkUtils.requiredWifiDirectPermission()] == true ||
            NetworkUtils.hasWifiDirectPermissions(context)
        if (!NetworkUtils.isWifiEnabled(context)) {
            showWifiDisconnectedAlert = true
        } else {
            viewModel.startServer(context)
            onShowConnectInterstitial()
            if (!granted) {
                Toast.makeText(
                    context,
                    "Grant Nearby Wi-Fi permission to broadcast 192.168.49.1 hotspot",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // Re-sync Wi-Fi radio and Shizuku service state whenever returning from panels/Shizuku
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshNetwork()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Clear Wi-Fi disconnected notice & auto-connect once Wi-Fi becomes enabled
    LaunchedEffect(wifiDirectState.isWifiEnabled) {
        if (wifiDirectState.isWifiEnabled) {
            showWifiDisconnectedAlert = false
            if (autoConnectWhenWifiReady && !serverState.isRunning) {
                autoConnectWhenWifiReady = false
                if (NetworkUtils.hasWifiDirectPermissions(context)) {
                    viewModel.startServer(context)
                    onShowConnectInterstitial()
                } else {
                    wifiPermLauncher.launch(NetworkUtils.requiredWifiDirectPermissions())
                }
            }
        }
    }

    LaunchedEffect(wifiDirectState.errorMessage) {
        val err = wifiDirectState.errorMessage
        if (!err.isNullOrBlank() && serverState.isRunning) {
            Toast.makeText(context, err, Toast.LENGTH_LONG).show()
        }
    }

    val onConnectToggle: () -> Unit = {
        if (serverState.isRunning) {
            showWifiDisconnectedAlert = false
            autoConnectWhenWifiReady = false
            viewModel.toggleServer(context)
        } else if (!NetworkUtils.isWifiEnabled(context)) {
            showWifiDisconnectedAlert = true
        } else if (NetworkUtils.hasWifiDirectPermissions(context)) {
            showWifiDisconnectedAlert = false
            viewModel.toggleServer(context)
            onShowConnectInterstitial()
        } else {
            wifiPermLauncher.launch(NetworkUtils.requiredWifiDirectPermissions())
        }
    }

    val activeProxyIp = wifiDirectState.groupOwnerIp
        .ifBlank { serverState.hostIp }
        .ifBlank { FIXED_DEFAULT_IP }
    val activeProxyPort = if (serverState.isRunning) serverState.port else proxyConfig.port

    HomeScreenContent(
        sharingMode = sharingMode,
        isRunning = serverState.isRunning,
        startedAt = serverState.startedAtMillis,
        proxyIp = activeProxyIp,
        proxyPort = activeProxyPort,
        serverErrorMessage = serverState.errorMessage,
        shizukuState = shizukuState,
        autoDisconnectState = autoDisconnectState,
        showWifiDisconnectedAlert = showWifiDisconnectedAlert,
        onSelectMode = { viewModel.setSharingMode(it) },
        onSelectAutoDisconnectHours = { viewModel.setAutoDisconnectHours(it) },
        onConnectToggle = {
            viewModel.clearServerError()
            onConnectToggle()
        },
        onOpenSettings = { showSettingsDialog = true },
        onConnectWifi = {
            autoConnectWhenWifiReady = true
            viewModel.connectWifi(context)
        },
        onDismissWifiAlert = {
            autoConnectWhenWifiReady = false
            showWifiDisconnectedAlert = false
        },
        onDismissServerError = { viewModel.clearServerError() },
        onSelectDirectTransport = { viewModel.selectDirectTransport(it) },
        onToggleDirectRouting = {
            val isConnectingStart = !shizukuState.isDirectRoutingActive && !shizukuState.isConnecting
            viewModel.toggleDirectSharing()
            if (isConnectingStart) {
                onShowConnectInterstitial()
            }
        },
        onOpenShizuku = { viewModel.openShizukuApp(context) },
        onRequestShizukuPermission = { viewModel.requestShizukuPermission() },
        onDismissShizukuError = { viewModel.clearShizukuError() },
        modifier = modifier
    )

    // Unified Single-Page Settings Dialog: Live Wi-Fi Hotspot + Network Name & Password + Save
    if (showSettingsDialog) {
        QuickSettingsDialog(
            proxyConfig = proxyConfig,
            wifiDirectState = wifiDirectState,
            shizukuState = shizukuState,
            isRunning = serverState.isRunning,
            proxyIp = activeProxyIp,
            proxyPort = activeProxyPort,
            onToggleLiveHotspot = {
                showSettingsDialog = false
                onConnectToggle()
            },
            onSave = { newSsid, newPass ->
                viewModel.updateHotspotCredentials(newSsid, newPass)
                showSettingsDialog = false
                Toast.makeText(
                    context,
                    "Settings saved",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onDismiss = { showSettingsDialog = false }
        )
    }
}

@Composable
fun HomeScreenContent(
    sharingMode: SharingMode,
    isRunning: Boolean,
    startedAt: Long?,
    proxyIp: String = FIXED_DEFAULT_IP,
    proxyPort: Int = FIXED_DEFAULT_PORT,
    serverErrorMessage: String? = null,
    shizukuState: ShizukuState,
    autoDisconnectState: AutoDisconnectState = AutoDisconnectState(),
    showWifiDisconnectedAlert: Boolean,
    onSelectMode: (SharingMode) -> Unit,
    onSelectAutoDisconnectHours: (Int?) -> Unit = {},
    onConnectToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    onConnectWifi: () -> Unit,
    onDismissWifiAlert: () -> Unit,
    onDismissServerError: () -> Unit = {},
    onSelectDirectTransport: (DirectTransport) -> Unit,
    onToggleDirectRouting: () -> Unit,
    onOpenShizuku: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onDismissShizukuError: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isAnyConnected = isRunning || shizukuState.isDirectRoutingActive

    if (sharingMode == SharingMode.PROXY) {
        BoxWithConstraints(
            modifier = modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            val isCompactHeight = maxHeight < 680.dp

            if (isCompactHeight) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 20.dp, end = 20.dp, top = 56.dp, bottom = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    CircularCyberHarmonizedConnectButton(
                        isRunning = isRunning,
                        startedAt = startedAt,
                        onClick = onConnectToggle
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    ModeSwitcherBar(
                        sharingMode = sharingMode,
                        isConnected = isAnyConnected,
                        onSelectMode = onSelectMode,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp)
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    AutoDisconnectTimerBar(
                        autoDisconnectState = autoDisconnectState,
                        sharingMode = sharingMode,
                        isConnected = isAnyConnected,
                        onSelectHours = onSelectAutoDisconnectHours,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp)
                    )
                }
            } else {
                // 2. Centered Connect button aligned inside the background wallpaper circle
                Box(
                    modifier = Modifier.align(Alignment.Center),
                    contentAlignment = Alignment.Center
                ) {
                    CircularCyberHarmonizedConnectButton(
                        isRunning = isRunning,
                        startedAt = startedAt,
                        onClick = onConnectToggle
                    )
                }

                // 3. Mode Switcher, Auto-Disconnect Timer & Proxy IP pill cleanly positioned below the circle
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(
                            top = (maxHeight / 2) + 104.dp,
                            start = 20.dp,
                            end = 20.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    ModeSwitcherBar(
                        sharingMode = sharingMode,
                        isConnected = isAnyConnected,
                        onSelectMode = onSelectMode,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp)
                    )

                    Spacer(modifier = Modifier.height(10.dp))

                    AutoDisconnectTimerBar(
                        autoDisconnectState = autoDisconnectState,
                        sharingMode = sharingMode,
                        isConnected = isAnyConnected,
                        onSelectHours = onSelectAutoDisconnectHours,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp)
                    )
                }
            }

            // 1. Minimal Top Bar overlaid at top-end so it never pushes the center Connect circle upward
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
            ) {
                TopSettingsBar(
                    isConnected = isAnyConnected,
                    onOpenSettings = onOpenSettings
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 20.dp),
                contentAlignment = Alignment.BottomCenter
            ) {
                androidx.compose.animation.AnimatedVisibility(
                    visible = showWifiDisconnectedAlert || !serverErrorMessage.isNullOrBlank(),
                    enter = fadeIn(tween(220)) + slideInVertically(initialOffsetY = { it / 2 }),
                    exit = fadeOut(tween(180)) + slideOutVertically(targetOffsetY = { it / 2 })
                ) {
                    if (showWifiDisconnectedAlert) {
                        WifiDisconnectedNoticeCard(
                            onConnectWifi = onConnectWifi,
                            onDismiss = onDismissWifiAlert
                        )
                    } else if (!serverErrorMessage.isNullOrBlank()) {
                        ProxyErrorNoticeCard(
                            message = serverErrorMessage,
                            onDismiss = onDismissServerError
                        )
                    }
                }
            }
        }
    } else {
        Box(
            modifier = modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
        ) {
            // 1. Direct Shizuku Mode (full safe area so center circle & ModeSwitcher match Proxy Mode)
            DirectShizukuSection(
                shizukuState = shizukuState,
                onSelectTransport = onSelectDirectTransport,
                onToggleDirectRouting = onToggleDirectRouting,
                onOpenShizuku = onOpenShizuku,
                onRequestPermission = onRequestShizukuPermission,
                onDismissError = onDismissShizukuError,
                modifier = Modifier.fillMaxSize(),
                modeSwitcherSlot = {
                    ModeSwitcherBar(
                        sharingMode = sharingMode,
                        isConnected = isAnyConnected,
                        onSelectMode = onSelectMode,
                        modifier = Modifier.fillMaxWidth()
                    )
                },
                autoDisconnectSlot = {
                    AutoDisconnectTimerBar(
                        autoDisconnectState = autoDisconnectState,
                        sharingMode = sharingMode,
                        isConnected = isAnyConnected,
                        onSelectHours = onSelectAutoDisconnectHours,
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp)
                    )
                }
            )

            // 2. Minimal Top Bar with Settings button overlaid at top-end
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
            ) {
                TopSettingsBar(
                    isConnected = isAnyConnected,
                    onOpenSettings = onOpenSettings
                )
            }
        }
    }
}

@Composable
private fun WifiDisconnectedNoticeCard(
    onConnectWifi: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("wifi_disconnected_alert_card"),
        shape = RoundedCornerShape(18.dp),
        color = Color(0xFF16060C).copy(alpha = 0.96f),
        border = BorderStroke(1.5.dp, Color(0xFFFF1E42).copy(alpha = 0.75f)),
        tonalElevation = 12.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        modifier = Modifier.size(40.dp),
                        shape = CircleShape,
                        color = Color(0xFFFF1E42).copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, Color(0xFFFF1E42).copy(alpha = 0.5f))
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.WifiOff,
                                contentDescription = "Wi-Fi Disconnected",
                                tint = Color(0xFFFF3B5C),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Column {
                        Text(
                            text = "Wi-Fi Disconnected",
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp,
                            color = Color(0xFFFFE4E8)
                        )
                        Text(
                            text = "Wi-Fi is not connected. Turn on Wi-Fi to share internet.",
                            fontSize = 12.sp,
                            color = Color(0xFFD6A8B2)
                        )
                    }
                }

                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("dismiss_wifi_alert_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Dismiss Wi-Fi Alert",
                        tint = Color(0xFFB88A94),
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Button(
                onClick = onConnectWifi,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("connect_wifi_button"),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFE11D48),
                    contentColor = Color.White
                )
            ) {
                Icon(
                    imageVector = Icons.Default.Wifi,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Connect Wi-Fi",
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp
                )
            }
        }
    }
}

@Composable
private fun ProxyErrorNoticeCard(
    message: String,
    onDismiss: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("proxy_error_alert_card"),
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFF1A070D).copy(alpha = 0.96f),
        border = BorderStroke(1.2.dp, Color(0xFFFF1E42).copy(alpha = 0.7f)),
        tonalElevation = 10.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = message,
                fontSize = 12.sp,
                color = Color(0xFFFCA5A5),
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss Proxy Error",
                    tint = Color(0xFFB88A94),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

/**
 * Minimal Top Bar with Settings button only (top-end)
 */
@Composable
private fun TopSettingsBar(
    isConnected: Boolean,
    onOpenSettings: () -> Unit
) {
    val accentPrimary = if (isConnected) Color(0xFF22FF66) else Color(0xFFFF3B5C)
    val accentSecondary = if (isConnected) Color(0xFF047857) else Color(0xFF7F1D1D)
    val baseGradient = if (isConnected) {
        Brush.verticalGradient(listOf(Color(0xFF0A2E1A), Color(0xFF031209)))
    } else {
        Brush.verticalGradient(listOf(Color(0xFF290A14), Color(0xFF100308)))
    }
    val borderBrush = Brush.linearGradient(
        listOf(
            accentPrimary.copy(alpha = 0.85f),
            accentSecondary.copy(alpha = 0.4f),
            accentPrimary.copy(alpha = 0.65f)
        )
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(15.dp))
                .clickable { onOpenSettings() }
                .testTag("open_settings_dialog_button"),
            shape = RoundedCornerShape(15.dp),
            color = Color.Transparent,
            border = BorderStroke(1.3.dp, borderBrush),
            tonalElevation = 8.dp
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(baseGradient)
                    .background(
                        Brush.radialGradient(
                            listOf(
                                accentPrimary.copy(alpha = 0.22f),
                                Color.Transparent
                            )
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(id = R.drawable.ic_settings_pro),
                    contentDescription = "Settings",
                    tint = if (isConnected) Color(0xFFA7F3D0) else Color(0xFFFFD6DD),
                    modifier = Modifier.size(24.dp)
                )

                // Precision corner indicator dot
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(accentPrimary)
                )
            }
        }
    }
}

@Composable
private fun ProxyIpAddressCard(
    proxyIp: String,
    proxyPort: Int,
    isRunning: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var copiedRecently by remember { mutableStateOf(false) }

    LaunchedEffect(copiedRecently) {
        if (copiedRecently) {
            delay(1500)
            copiedRecently = false
        }
    }

    val accentColor = if (isRunning) Color(0xFF22FF66) else Color(0xFFFF3B5C)
    val secondaryColor = if (isRunning) Color(0xFF06B6D4) else Color(0xFFFB7185)
    val pillGradient = if (isRunning) {
        Brush.horizontalGradient(
            listOf(
                Color(0xFF062916).copy(alpha = 0.94f),
                Color(0xFF04170E).copy(alpha = 0.94f),
                Color(0xFF06241B).copy(alpha = 0.94f)
            )
        )
    } else {
        Brush.horizontalGradient(
            listOf(
                Color(0xFF240710).copy(alpha = 0.94f),
                Color(0xFF14040A).copy(alpha = 0.94f),
                Color(0xFF1E060F).copy(alpha = 0.94f)
            )
        )
    }
    val pillShape = RoundedCornerShape(percent = 50)

    val triggerCopy: () -> Unit = {
        copiedRecently = true
        copyToClipboard(context, "Proxy IP", proxyIp)
    }

    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(pillShape)
            .clickable { triggerCopy() }
            .testTag("proxy_ip_card"),
        shape = pillShape,
        color = Color.Transparent,
        border = BorderStroke(
            width = 1.2.dp,
            brush = Brush.linearGradient(
                listOf(
                    accentColor.copy(alpha = 0.85f),
                    secondaryColor.copy(alpha = 0.35f),
                    accentColor.copy(alpha = 0.70f)
                )
            )
        ),
        tonalElevation = 8.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(pillGradient)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 6.dp)
                    .size(30.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            listOf(
                                accentColor.copy(alpha = 0.28f),
                                accentColor.copy(alpha = 0.08f)
                            )
                        )
                    )
                    .border(1.dp, accentColor.copy(alpha = 0.55f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.WifiTethering,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(15.dp)
                )
            }

            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(horizontal = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(5.dp)
                            .clip(CircleShape)
                            .background(accentColor)
                    )
                    Text(
                        text = if (isRunning) "PROXY IP • LIVE" else "PROXY IP",
                        fontSize = 8.5.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = 0.7.sp,
                        color = if (isRunning) Color(0xFF6EE7B7) else Color(0xFFFDA4AF),
                        maxLines = 1
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Text(
                        text = proxyIp,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.2.sp,
                        color = Color(0xFFF8FAFC),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("proxy_ip_value")
                    )
                    Text(
                        text = ":$proxyPort",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.2.sp,
                        color = if (isRunning) Color(0xFF6EE7B7) else Color(0xFFFDA4AF),
                        maxLines = 1,
                        modifier = Modifier.testTag("proxy_port_value")
                    )
                }
            }

            IconButton(
                onClick = triggerCopy,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .size(48.dp)
                    .testTag("copy_proxy_ip_button")
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = if (copiedRecently) 0.28f else 0.14f))
                        .border(1.dp, accentColor.copy(alpha = 0.45f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (copiedRecently) Icons.Default.Check else Icons.Default.ContentCopy,
                        contentDescription = "Copy Proxy IP",
                        tint = accentColor,
                        modifier = Modifier.size(13.dp)
                    )
                }
            }
        }
    }
}

/**
 * Segmented mode switcher bar (Proxy Mode | Direct (Shizuku)) placed below Connect
 */
@Composable
private fun ModeSwitcherBar(
    sharingMode: SharingMode,
    isConnected: Boolean,
    onSelectMode: (SharingMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val accentColor by animateColorAsState(
        targetValue = if (isConnected) Color(0xFF22FF66) else Color(0xFFFF3B5C),
        animationSpec = tween(250),
        label = "mode_switcher_accent"
    )
    val barBrush = if (isConnected) {
        Brush.linearGradient(
            listOf(Color(0xFF072213).copy(alpha = 0.94f), Color(0xFF031009).copy(alpha = 0.94f))
        )
    } else {
        Brush.linearGradient(
            listOf(Color(0xFF1E060E).copy(alpha = 0.94f), Color(0xFF0B0307).copy(alpha = 0.94f))
        )
    }
    val borderBrush = if (isConnected) {
        Brush.linearGradient(
            listOf(accentColor.copy(alpha = 0.42f), Color(0xFF1E293B).copy(alpha = 0.55f))
        )
    } else {
        Brush.linearGradient(
            listOf(Color(0xFF8B1122).copy(alpha = 0.52f), Color(0xFF2B0A14).copy(alpha = 0.65f))
        )
    }
    val inactiveContentColor = if (isConnected) Color(0xFF94B8A6) else Color(0xFFC49FA6)

    Surface(
        modifier = modifier.heightIn(min = 50.dp),
        shape = RoundedCornerShape(16.dp),
        color = Color.Transparent,
        border = BorderStroke(1.dp, borderBrush),
        tonalElevation = 8.dp
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(barBrush)
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            ModeSegmentTab(
                label = "Proxy",
                icon = Icons.Default.Language,
                selected = sharingMode == SharingMode.PROXY,
                activeAccent = accentColor,
                inactiveColor = inactiveContentColor,
                onClick = { onSelectMode(SharingMode.PROXY) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("mode_tab_proxy")
            )
            ModeSegmentTab(
                label = "Direct",
                icon = Icons.Default.Bolt,
                selected = sharingMode == SharingMode.DIRECT_SHIZUKU,
                activeAccent = accentColor,
                inactiveColor = inactiveContentColor,
                onClick = { onSelectMode(SharingMode.DIRECT_SHIZUKU) },
                modifier = Modifier
                    .weight(1f)
                    .testTag("mode_tab_direct_shizuku")
            )
        }
    }
}

@Composable
private fun ModeSegmentTab(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    activeAccent: Color,
    inactiveColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val segmentBg = if (selected) {
        Brush.verticalGradient(
            listOf(
                activeAccent.copy(alpha = 0.28f),
                activeAccent.copy(alpha = 0.12f)
            )
        )
    } else {
        Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
    }

    Box(
        modifier = modifier
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(segmentBg)
            .then(
                if (selected) {
                    Modifier.border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            listOf(
                                activeAccent.copy(alpha = 0.85f),
                                activeAccent.copy(alpha = 0.45f)
                            )
                        ),
                        shape = RoundedCornerShape(12.dp)
                    )
                } else {
                    Modifier
                }
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 9.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (selected) activeAccent else inactiveColor,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) Color(0xFFF8FAFC) else inactiveColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * Precision cyber-neon auto-disconnect timer selector (1h–8h) positioned below ModeSwitcherBar
 */
@Composable
private fun AutoDisconnectTimerBar(
    autoDisconnectState: AutoDisconnectState,
    sharingMode: SharingMode,
    isConnected: Boolean,
    onSelectHours: (Int?) -> Unit,
    modifier: Modifier = Modifier
) {
    val selectedHours = autoDisconnectState.selectedHours
    val disconnectAtMillis = autoDisconnectState.disconnectAtMillis
    val isCountingDown = disconnectAtMillis != null && isConnected

    var remainingSeconds by remember { mutableLongStateOf(0L) }
    LaunchedEffect(disconnectAtMillis, isConnected) {
        if (disconnectAtMillis != null && isConnected) {
            while (true) {
                val rem = ((disconnectAtMillis - System.currentTimeMillis()) / 1000L).coerceAtLeast(0L)
                remainingSeconds = rem
                delay(1000L)
            }
        } else {
            remainingSeconds = 0L
        }
    }

    val targetAccent = if (isConnected) Color(0xFF22FF66) else Color(0xFFFF3B5C)
    val targetSecondaryAccent = if (isConnected) Color(0xFF10B981) else Color(0xFFFB7185)
    val accentColor by animateColorAsState(
        targetValue = targetAccent,
        animationSpec = tween(250),
        label = "timer_accent"
    )
    val secondaryAccent by animateColorAsState(
        targetValue = targetSecondaryAccent,
        animationSpec = tween(250),
        label = "timer_secondary_accent"
    )

    val cardBrush = if (isConnected) {
        Brush.linearGradient(
            listOf(Color(0xFF072213).copy(alpha = 0.94f), Color(0xFF031009).copy(alpha = 0.94f))
        )
    } else {
        Brush.linearGradient(
            listOf(Color(0xFF1E060E).copy(alpha = 0.94f), Color(0xFF0B0307).copy(alpha = 0.94f))
        )
    }

    val borderBrush = if (selectedHours != null) {
        Brush.linearGradient(
            listOf(
                accentColor.copy(alpha = 0.82f),
                secondaryAccent.copy(alpha = 0.32f),
                accentColor.copy(alpha = 0.68f)
            )
        )
    } else if (isConnected) {
        Brush.linearGradient(
            listOf(accentColor.copy(alpha = 0.42f), Color(0xFF1E293B).copy(alpha = 0.55f))
        )
    } else {
        Brush.linearGradient(
            listOf(Color(0xFF8B1122).copy(alpha = 0.52f), Color(0xFF2B0A14).copy(alpha = 0.65f))
        )
    }

    val pulseTransition = rememberInfiniteTransition(label = "timer_live_dot")
    val liveDotAlpha by pulseTransition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "live_dot_alpha"
    )

    val progressFraction by animateFloatAsState(
        targetValue = if (isCountingDown && selectedHours != null && selectedHours > 0) {
            (remainingSeconds.toFloat() / (selectedHours * 3600f)).coerceIn(0f, 1f)
        } else {
            0f
        },
        animationSpec = spring(stiffness = 300f),
        label = "timer_progress"
    )

    Surface(
        modifier = modifier
            .heightIn(min = 50.dp)
            .testTag("auto_disconnect_timer_bar"),
        shape = RoundedCornerShape(16.dp),
        color = Color.Transparent,
        border = BorderStroke(1.dp, borderBrush),
        tonalElevation = 8.dp
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(cardBrush)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                for (hour in 1..8) {
                    val isSelected = selectedHours == hour
                    val segmentBg = if (isSelected) {
                        Brush.verticalGradient(
                            listOf(
                                accentColor.copy(alpha = 0.28f),
                                accentColor.copy(alpha = 0.12f)
                            )
                        )
                    } else {
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Transparent)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 42.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(segmentBg)
                            .then(
                                if (isSelected) {
                                    Modifier.border(
                                        width = 1.dp,
                                        brush = Brush.verticalGradient(
                                            listOf(
                                                accentColor.copy(alpha = 0.85f),
                                                accentColor.copy(alpha = 0.45f)
                                            )
                                        ),
                                        shape = RoundedCornerShape(12.dp)
                                    )
                                } else {
                                    Modifier
                                }
                            )
                            .clickable {
                                onSelectHours(if (isSelected) null else hour)
                            }
                            .testTag("auto_disconnect_${hour}h"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "${hour}h",
                            fontSize = 14.5.sp,
                            fontWeight = if (isSelected) FontWeight.Black else FontWeight.Bold,
                            color = if (isSelected) Color.White else Color(0xFFCBD5E1),
                            maxLines = 1,
                            softWrap = false
                        )

                        if (isSelected) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(top = 5.dp, end = 5.dp)
                                    .size(5.dp)
                                    .clip(CircleShape)
                                    .background(
                                        accentColor.copy(alpha = if (isCountingDown) liveDotAlpha else 0.95f)
                                    )
                            )
                        }
                    }
                }
            }

            // Sleek Countdown Progress Hairline along bottom edge when active
            if (isCountingDown) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomStart)
                        .padding(horizontal = 8.dp)
                        .height(2.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.08f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progressFraction.coerceAtLeast(0.02f))
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(
                                Brush.horizontalGradient(listOf(accentColor, secondaryAccent))
                            )
                    )
                }
            }
        }
    }
}

@Composable
private fun CircularCyberHarmonizedConnectButton(
    isRunning: Boolean,
    startedAt: Long?,
    onClick: () -> Unit
) {
    val infiniteTransition = rememberInfiniteTransition(label = "circ_connect_anim")

    val rotationAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(6000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "rotation"
    )

    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (isRunning) 1.07f else 1.03f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse_scale"
    )

    val auraAlpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.75f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "aura_alpha"
    )

    var elapsedSeconds by remember { mutableLongStateOf(0L) }
    LaunchedEffect(isRunning, startedAt) {
        if (isRunning && startedAt != null) {
            while (true) {
                elapsedSeconds = (System.currentTimeMillis() - startedAt) / 1000
                delay(1000)
            }
        } else {
            elapsedSeconds = 0L
        }
    }

    val timerText = remember(elapsedSeconds) {
        val hrs = elapsedSeconds / 3600
        val mins = (elapsedSeconds % 3600) / 60
        val secs = elapsedSeconds % 60
        if (hrs > 0) "%02d:%02d:%02d".format(hrs, mins, secs) else "%02d:%02d".format(mins, secs)
    }

    val cyberRed = Color(0xFFFF2424)
    val cyberGreen = Color(0xFF1EE83B)

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(190.dp)
    ) {
        // 1. Outer breathing radial aura matching background
        Box(
            modifier = Modifier
                .size(190.dp)
                .scale(pulseScale)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        listOf(
                            (if (isRunning) cyberGreen else cyberRed).copy(alpha = auraAlpha * 0.48f),
                            Color.Transparent
                        )
                    )
                )
        )

        // 2. Rotating high-tech neon gradient border ring
        Box(
            modifier = Modifier
                .size(164.dp)
                .rotate(rotationAngle)
                .clip(CircleShape)
                .background(
                    Brush.sweepGradient(
                        if (isRunning) {
                            listOf(
                                Color(0xFF1EE83B),
                                Color(0xFF39FF5A),
                                Color(0xFF0FA828),
                                Color.Transparent,
                                Color(0xFF1EE83B)
                            )
                        } else {
                            listOf(
                                Color(0xFFFF2424),
                                Color(0xFFE01414),
                                Color(0xFF990A0A),
                                Color.Transparent,
                                Color(0xFFFF2424)
                            )
                        }
                    )
                )
        )

        // 3. Inner dark obsidian bevel ring blended with wallpaper
        Box(
            modifier = Modifier
                .size(150.dp)
                .clip(CircleShape)
                .background(
                    if (isRunning) Color(0xFF020D04).copy(alpha = 0.80f)
                    else Color(0xFF0A0102).copy(alpha = 0.80f)
                )
                .border(
                    BorderStroke(
                        1.dp,
                        (if (isRunning) cyberGreen else cyberRed).copy(alpha = 0.55f)
                    ),
                    CircleShape
                )
        )

        // 4. Central Interactive Circular Button
        Surface(
            modifier = Modifier
                .size(136.dp)
                .clip(CircleShape)
                .clickable { onClick() }
                .testTag("power_toggle_button"),
            shape = CircleShape,
            color = if (isRunning) Color(0xFF031206).copy(alpha = 0.78f) else Color(0xFF0D0202).copy(alpha = 0.78f),
            border = BorderStroke(
                width = if (isRunning) 3.dp else 2.5.dp,
                brush = if (isRunning) {
                    Brush.linearGradient(listOf(Color(0xFF1EE83B), Color(0xFF39FF5A), Color(0xFF10B932)))
                } else {
                    Brush.linearGradient(listOf(Color(0xFFFF2E2E), Color(0xFFCC1111), Color(0xFFFF4D4D)))
                }
            ),
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = if (isRunning) Icons.Default.Security else Icons.Default.PowerSettingsNew,
                    contentDescription = "Toggle Server",
                    modifier = Modifier.size(46.dp),
                    tint = if (isRunning) Color(0xFF39FF5A) else Color(0xFFFF3333)
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (isRunning) "DISCONNECT" else "CONNECT",
                    fontWeight = FontWeight.Black,
                    fontSize = if (isRunning) 11.5.sp else 13.5.sp,
                    letterSpacing = 1.5.sp,
                    color = if (isRunning) Color(0xFFD6FFE0) else Color(0xFFFFE5E5)
                )
                if (isRunning) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = timerText,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFFB9F6CA)
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickSettingsDialog(
    proxyConfig: ProxyConfig,
    wifiDirectState: WifiDirectState,
    shizukuState: ShizukuState,
    isRunning: Boolean,
    proxyIp: String = FIXED_DEFAULT_IP,
    proxyPort: Int = FIXED_DEFAULT_PORT,
    onToggleLiveHotspot: () -> Unit,
    onSave: (ssid: String, password: String) -> Unit,
    onDismiss: () -> Unit
) {
    val ctx = LocalContext.current
    val isLive = isRunning && wifiDirectState.isGroupActive
    val isDirectActive = shizukuState.isDirectRoutingActive
    val isAnyConnected = isRunning || isDirectActive
    val isReady = shizukuState.isServiceRunning && shizukuState.hasPermission

    val displaySsid = WifiDirectManager.formatDisplaySsid(
        if (isLive && wifiDirectState.ssid.isNotBlank()) {
            wifiDirectState.ssid
        } else {
            proxyConfig.hotspotSsid
        }
    )
    val displayPassword = if (isLive && wifiDirectState.passphrase.isNotBlank()) {
        wifiDirectState.passphrase
    } else {
        proxyConfig.hotspotPassword
    }

    var ssidVal by remember(proxyConfig.hotspotSsid) {
        mutableStateOf(WifiDirectManager.formatDisplaySsid(proxyConfig.hotspotSsid))
    }
    var passVal by remember(proxyConfig.hotspotPassword) {
        mutableStateOf(proxyConfig.hotspotPassword)
    }
    var passVisible by remember { mutableStateOf(false) }
    var validationError by remember { mutableStateOf<String?>(null) }
    var showGuideDialog by remember { mutableStateOf(false) }

    // Cohesive theme harmonized with active (Emerald) vs standby (Crimson) state
    val primaryAccent = if (isAnyConnected) Color(0xFF10B981) else Color(0xFFFF3B5C)
    val secondaryAccent = if (isAnyConnected) Color(0xFF22FF66) else Color(0xFFD93848)
    val buttonPrimaryBg = if (isAnyConnected) Color(0xFF059669) else Color(0xFFB91C32)
    val sheetBg = if (isAnyConnected) Color(0xFF030E08).copy(alpha = 0.96f) else Color(0xFF0D0205).copy(alpha = 0.96f)
    val sectionBg = if (isAnyConnected) Color(0xFF06180F) else Color(0xFF160509)
    val liveSectionBg = Color(0xFF072216)
    val fieldBg = if (isAnyConnected) Color(0xFF04120B) else Color(0xFF110307)
    val cancelBg = if (isAnyConnected) Color(0xFF0A2417) else Color(0xFF22070D)
    val titleWhite = Color(0xFFF8FAFC)
    val mutedSlate = if (isAnyConnected) Color(0xFF94B8A6) else Color(0xFFB89EA3)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 520.dp)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            shape = RoundedCornerShape(24.dp),
            color = sheetBg,
            border = BorderStroke(
                width = 1.2.dp,
                brush = Brush.linearGradient(
                    listOf(
                        primaryAccent.copy(alpha = 0.65f),
                        primaryAccent.copy(alpha = 0.18f),
                        secondaryAccent.copy(alpha = 0.50f)
                    )
                )
            ),
            tonalElevation = 16.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // 1. Compact Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    Brush.linearGradient(
                                        listOf(
                                            primaryAccent.copy(alpha = 0.28f),
                                            primaryAccent.copy(alpha = 0.08f)
                                        )
                                    )
                                )
                                .border(
                                    1.dp,
                                    primaryAccent.copy(alpha = 0.55f),
                                    RoundedCornerShape(12.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Wifi,
                                contentDescription = null,
                                tint = if (isAnyConnected) Color(0xFF6EE7B7) else Color(0xFFFFB3C0),
                                modifier = Modifier.size(19.dp)
                            )
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                            Text(
                                text = "Settings",
                                fontWeight = FontWeight.ExtraBold,
                                fontSize = 17.sp,
                                letterSpacing = 0.2.sp,
                                color = titleWhite
                            )
                            Text(
                                text = "Gateway, Hotspot & Credentials",
                                fontSize = 11.sp,
                                color = mutedSlate,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("close_settings_button")
                    ) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(Color.White.copy(alpha = 0.06f))
                                .border(1.dp, Color.White.copy(alpha = 0.12f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Close Settings",
                                tint = titleWhite.copy(alpha = 0.85f),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                HorizontalDivider(color = Color.White.copy(alpha = 0.07f))

                // 2. Section: Connection & Gateway
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SettingsSectionHeader(
                        title = "CONNECTION & GATEWAY",
                        accentColor = primaryAccent
                    )

                    // Direct Routing Status & Setup Guide Strip
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_direct_status_strip"),
                        shape = RoundedCornerShape(14.dp),
                        color = if (isDirectActive) liveSectionBg else sectionBg,
                        border = BorderStroke(
                            1.dp,
                            if (isDirectActive) Color(0xFF10B981).copy(alpha = 0.55f) else primaryAccent.copy(alpha = 0.30f)
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(26.dp)
                                        .clip(CircleShape)
                                        .background(primaryAccent.copy(alpha = 0.15f))
                                        .border(1.dp, primaryAccent.copy(alpha = 0.35f), CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.WifiTethering,
                                        contentDescription = null,
                                        tint = if (isDirectActive) Color(0xFF22FF88) else primaryAccent,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                                Column {
                                    Text(
                                        text = "DIRECT ROUTING",
                                        fontSize = 8.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = 0.7.sp,
                                        color = mutedSlate
                                    )
                                    Text(
                                        text = shizukuState.selectedTransport.softApLabel,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = titleWhite,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                DirectStatusBadgePill(shizukuState = shizukuState)

                                Box(
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { showGuideDialog = true }
                                        .testTag("direct_guide_button"),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(9.dp),
                                        color = primaryAccent.copy(alpha = 0.14f),
                                        border = BorderStroke(1.dp, primaryAccent.copy(alpha = 0.42f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(2.dp)
                                        ) {
                                            Text(
                                                text = "Guide",
                                                fontSize = 10.5.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = if (isReady || isAnyConnected) Color(0xFFE2E8F0) else Color(0xFFFFD6DD)
                                            )
                                            Icon(
                                                imageVector = Icons.Default.ExpandMore,
                                                contentDescription = "Open Setup Guide",
                                                tint = primaryAccent,
                                                modifier = Modifier.size(13.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Proxy Gateway Address Card (with tap-to-copy, centered 192.168.49.1:8282)
                    ProxyIpAddressCard(
                        proxyIp = proxyIp,
                        proxyPort = proxyPort,
                        isRunning = isRunning,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                // 3. Section: Live Wi-Fi Hotspot Overview (tap card to start/stop hotspot)
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SettingsSectionHeader(
                        title = "WIFI HOTSPOT",
                        accentColor = primaryAccent
                    )

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { onToggleLiveHotspot() }
                            .testTag("live_wifi_hotspot_card"),
                        shape = RoundedCornerShape(14.dp),
                        color = if (isLive) liveSectionBg else sectionBg,
                        border = BorderStroke(
                            1.dp,
                            if (isLive) Color(0xFF10B981).copy(alpha = 0.55f) else primaryAccent.copy(alpha = 0.30f)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Wifi,
                                        contentDescription = null,
                                        tint = if (isLive) Color(0xFF34D399) else secondaryAccent,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Text(
                                        text = "LIVE WIFI HOTSPOT",
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        letterSpacing = 0.7.sp,
                                        color = if (isLive) Color(0xFF6EE7B7) else Color(0xFFF4B8BF)
                                    )
                                }

                                Surface(
                                    shape = CircleShape,
                                    color = if (isLive) Color(0xFF10B981).copy(alpha = 0.18f) else primaryAccent.copy(alpha = 0.14f),
                                    border = BorderStroke(
                                        1.dp,
                                        if (isLive) Color(0xFF10B981).copy(alpha = 0.5f) else primaryAccent.copy(alpha = 0.45f)
                                    )
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(5.dp)
                                                .clip(CircleShape)
                                                .background(if (isLive) Color(0xFF22FF66) else primaryAccent)
                                        )
                                        Text(
                                            text = if (isLive) "LIVE" else "READY",
                                            fontSize = 9.sp,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = if (isLive) Color(0xFFA7F3D0) else Color(0xFFFADADD)
                                        )
                                    }
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                HotspotDetailTile(
                                    label = "NETWORK NAME",
                                    value = displaySsid,
                                    accentColor = if (isLive) Color(0xFF34D399) else secondaryAccent,
                                    mutedColor = mutedSlate,
                                    valueColor = titleWhite,
                                    tileBg = fieldBg,
                                    copyDescription = "Copy Network Name",
                                    onCopy = { copyToClipboard(ctx, "Network Name", displaySsid) },
                                    modifier = Modifier.weight(1f)
                                )

                                if (displayPassword.isNotBlank()) {
                                    HotspotDetailTile(
                                        label = "PASSWORD",
                                        value = displayPassword,
                                        accentColor = if (isLive) Color(0xFF34D399) else secondaryAccent,
                                        mutedColor = mutedSlate,
                                        valueColor = if (isLive) Color(0xFFD1FAE5) else Color(0xFFE7D6D8),
                                        tileBg = fieldBg,
                                        copyDescription = "Copy Wi-Fi Password",
                                        onCopy = { copyToClipboard(ctx, "Wi-Fi Password", displayPassword) },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                    }
                }

                // 4. Section: Edit Hotspot Credentials
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SettingsSectionHeader(
                        title = "EDIT CREDENTIALS",
                        accentColor = primaryAccent
                    )

                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = sectionBg,
                        border = BorderStroke(1.dp, primaryAccent.copy(alpha = 0.25f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            CompactCredentialField(
                                value = ssidVal,
                                onValueChange = {
                                    ssidVal = it
                                    validationError = null
                                },
                                label = "NETWORK NAME",
                                icon = Icons.Default.Wifi,
                                primaryAccent = primaryAccent,
                                secondaryAccent = secondaryAccent,
                                fieldBg = fieldBg,
                                titleWhite = titleWhite,
                                mutedSlate = mutedSlate,
                                modifier = Modifier.testTag("edit_ssid_input")
                            )

                            CompactCredentialField(
                                value = passVal,
                                onValueChange = {
                                    passVal = it
                                    validationError = null
                                },
                                label = "PASSWORD",
                                icon = Icons.Default.Lock,
                                primaryAccent = primaryAccent,
                                secondaryAccent = secondaryAccent,
                                fieldBg = fieldBg,
                                titleWhite = titleWhite,
                                mutedSlate = mutedSlate,
                                visualTransformation = if (passVisible) VisualTransformation.None else PasswordVisualTransformation(),
                                trailingIcon = {
                                    IconButton(
                                        onClick = { passVisible = !passVisible },
                                        modifier = Modifier.size(48.dp)
                                    ) {
                                        Icon(
                                            imageVector = if (passVisible) Icons.Default.Visibility else Icons.Default.VisibilityOff,
                                            contentDescription = if (passVisible) "Hide password" else "Show password",
                                            tint = mutedSlate,
                                            modifier = Modifier.size(17.dp)
                                        )
                                    }
                                },
                                modifier = Modifier.testTag("edit_password_input")
                            )

                            if (validationError != null) {
                                Text(
                                    text = validationError!!,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFFFBBF24),
                                    modifier = Modifier.padding(horizontal = 2.dp)
                                )
                            } else {
                                Text(
                                    text = "Password must be 8–63 characters",
                                    fontSize = 10.5.sp,
                                    color = mutedSlate,
                                    modifier = Modifier.padding(horizontal = 2.dp)
                                )
                            }
                        }
                    }
                }

                // 5. Action Footer
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("cancel_settings_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cancelBg,
                            contentColor = Color(0xFFE2E8F0)
                        )
                    ) {
                        Text("Cancel", fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp)
                    }

                    Button(
                        onClick = {
                            val trimmedSsid = ssidVal.trim()
                            when {
                                trimmedSsid.isEmpty() -> {
                                    validationError = "Network name cannot be empty"
                                }
                                passVal.length !in 8..63 -> {
                                    validationError = "Password must be between 8 and 63 characters"
                                }
                                else -> {
                                    validationError = null
                                    onSave(trimmedSsid, passVal)
                                }
                            }
                        },
                        modifier = Modifier
                            .weight(1.35f)
                            .heightIn(min = 48.dp)
                            .testTag("save_credentials_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = buttonPrimaryBg,
                            contentColor = Color.White
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Save Changes", fontWeight = FontWeight.Bold, fontSize = 13.5.sp)
                    }
                }
            }
        }
    }

    if (showGuideDialog) {
        DirectRoutingGuideDialog(onDismiss = { showGuideDialog = false })
    }
}

@Composable
private fun SettingsSectionHeader(
    title: String,
    accentColor: Color
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(10.dp)
                .clip(CircleShape)
                .background(accentColor)
        )
        Text(
            text = title,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.sp,
            color = Color(0xFF94A3B8)
        )
    }
}

@Composable
private fun HotspotDetailTile(
    label: String,
    value: String,
    accentColor: Color,
    mutedColor: Color,
    valueColor: Color,
    tileBg: Color,
    copyDescription: String,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(11.dp))
            .clickable { onCopy() },
        shape = RoundedCornerShape(11.dp),
        color = tileBg,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.24f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 9.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 6.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = label,
                    fontSize = 8.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.5.sp,
                    color = mutedColor,
                    maxLines = 1
                )
                Text(
                    text = value,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = valueColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Box(
                modifier = Modifier
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(accentColor.copy(alpha = 0.14f))
                    .border(1.dp, accentColor.copy(alpha = 0.35f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.ContentCopy,
                    contentDescription = copyDescription,
                    tint = accentColor,
                    modifier = Modifier.size(11.dp)
                )
            }
        }
    }
}

@Composable
private fun CompactCredentialField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    primaryAccent: Color,
    secondaryAccent: Color,
    fieldBg: Color,
    titleWhite: Color,
    mutedSlate: Color,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    trailingIcon: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var isFocused by remember { mutableStateOf(false) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp),
        color = fieldBg,
        border = BorderStroke(
            width = if (isFocused) 1.3.dp else 1.dp,
            color = if (isFocused) primaryAccent else primaryAccent.copy(alpha = 0.30f)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 11.dp, end = if (trailingIcon != null) 0.dp else 11.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (isFocused) secondaryAccent else mutedSlate,
                modifier = Modifier.size(17.dp)
            )
            Spacer(modifier = Modifier.width(9.dp))
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = label,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.6.sp,
                    color = if (isFocused) primaryAccent else mutedSlate,
                    maxLines = 1
                )
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    visualTransformation = visualTransformation,
                    textStyle = TextStyle(
                        color = titleWhite,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace
                    ),
                    cursorBrush = SolidColor(secondaryAccent),
                    modifier = modifier
                        .fillMaxWidth()
                        .onFocusChanged { isFocused = it.isFocused }
                )
            }
            if (trailingIcon != null) {
                trailingIcon()
            }
        }
    }
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "$label copied", Toast.LENGTH_SHORT).show()
}

@Preview(showSystemUi = true, showBackground = true, backgroundColor = 0xFF000000, name = "Standby Screen")
@Composable
private fun HomeScreenStandbyPreview() {
    MyApplicationTheme(darkTheme = true) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            HomeScreenContent(
                sharingMode = SharingMode.PROXY,
                isRunning = false,
                startedAt = null,
                shizukuState = ShizukuState(),
                showWifiDisconnectedAlert = false,
                onSelectMode = {},
                onConnectToggle = {},
                onOpenSettings = {},
                onConnectWifi = {},
                onDismissWifiAlert = {},
                onSelectDirectTransport = {},
                onToggleDirectRouting = {},
                onOpenShizuku = {},
                onRequestShizukuPermission = {},
                onDismissShizukuError = {}
            )
        }
    }
}

@Preview(showSystemUi = true, showBackground = true, backgroundColor = 0xFF000000, name = "Direct Shizuku Mode")
@Composable
private fun HomeScreenDirectShizukuPreview() {
    MyApplicationTheme(darkTheme = true) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            HomeScreenContent(
                sharingMode = SharingMode.DIRECT_SHIZUKU,
                isRunning = false,
                startedAt = null,
                shizukuState = ShizukuState(),
                showWifiDisconnectedAlert = false,
                onSelectMode = {},
                onConnectToggle = {},
                onOpenSettings = {},
                onConnectWifi = {},
                onDismissWifiAlert = {},
                onSelectDirectTransport = {},
                onToggleDirectRouting = {},
                onOpenShizuku = {},
                onRequestShizukuPermission = {},
                onDismissShizukuError = {}
            )
        }
    }
}

@Preview(showSystemUi = true, showBackground = true, backgroundColor = 0xFF000000, name = "Connected Screen")
@Composable
private fun HomeScreenConnectedPreview() {
    MyApplicationTheme(darkTheme = true) {
        Box(modifier = Modifier.fillMaxSize().background(Color(0xFF020B05))) {
            HomeScreenContent(
                sharingMode = SharingMode.PROXY,
                isRunning = true,
                startedAt = System.currentTimeMillis() - 65_000L,
                shizukuState = ShizukuState(),
                showWifiDisconnectedAlert = false,
                onSelectMode = {},
                onConnectToggle = {},
                onOpenSettings = {},
                onConnectWifi = {},
                onDismissWifiAlert = {},
                onSelectDirectTransport = {},
                onToggleDirectRouting = {},
                onOpenShizuku = {},
                onRequestShizukuPermission = {},
                onDismissShizukuError = {}
            )
        }
    }
}
