package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.model.DirectTransport
import com.example.model.ShizukuState
import com.example.util.NetworkUtils
import kotlinx.coroutines.delay

@Composable
fun DirectShizukuSection(
    shizukuState: ShizukuState,
    onSelectTransport: (DirectTransport) -> Unit,
    onToggleDirectRouting: () -> Unit,
    onOpenShizuku: () -> Unit,
    onRequestPermission: () -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
    modeSwitcherSlot: (@Composable () -> Unit)? = null,
    autoDisconnectSlot: (@Composable () -> Unit)? = null
) {
    val isActive = shizukuState.isDirectRoutingActive
    val isConnecting = shizukuState.isConnecting
    val isReady = shizukuState.isServiceRunning && shizukuState.hasPermission

    val accentCyan = Color(0xFF22D3EE)
    val accentEmerald = Color(0xFF10B981)
    val accentGreenNeon = Color(0xFF22FF88)
    val accentRed = Color(0xFFF41E46)
    val darkDashboardBg = Color(0xFF061018)

    val dashboardBorderBrush = if (isActive) {
        Brush.linearGradient(listOf(accentCyan, accentEmerald, accentCyan))
    } else if (isReady) {
        Brush.linearGradient(listOf(accentCyan.copy(alpha = 0.7f), accentEmerald.copy(alpha = 0.55f)))
    } else {
        Brush.linearGradient(listOf(accentRed.copy(alpha = 0.55f), Color(0xFF334155)))
    }

    val headerAndTelemetryContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 600.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Main Neon-Bordered Direct VPN Bound Telemetry Card
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                color = darkDashboardBg.copy(alpha = 0.92f),
                border = BorderStroke(1.3.dp, dashboardBorderBrush),
                tonalElevation = 10.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(9.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    // Telemetry Row 1: DOWNLOAD & UPLOAD Speed + Totals
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SpeedTelemetryCard(
                            title = "DOWNLOAD",
                            speedText = NetworkUtils.formatSpeed(shizukuState.downloadSpeedBytes),
                            totalText = "Total: ${NetworkUtils.formatBytes(shizukuState.bytesDownloaded)}",
                            icon = Icons.Default.ArrowDownward,
                            accentColor = accentCyan,
                            badgeBg = Color(0xFF0A2E3F),
                            cardBg = Color(0xFF07131E),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag("telemetry_download_card")
                        )

                        SpeedTelemetryCard(
                            title = "UPLOAD",
                            speedText = NetworkUtils.formatSpeed(shizukuState.uploadSpeedBytes),
                            totalText = "Total: ${NetworkUtils.formatBytes(shizukuState.bytesUploaded)}",
                            icon = Icons.Default.ArrowUpward,
                            accentColor = accentGreenNeon,
                            badgeBg = Color(0xFF082F22),
                            cardBg = Color(0xFF061614),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag("telemetry_upload_card")
                        )
                    }

                    // Telemetry Row 2: INTERFACE | ROUTE (VPN Bound) | CLIENTS
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        MetricInfoCard(
                            label = "INTERFACE",
                            value = shizukuState.tunInterfaceName ?: "Standby",
                            icon = Icons.Default.Dns,
                            iconTint = Color(0xFF38BDF8),
                            valueColor = Color(0xFFF8FAFC),
                            borderColor = Color(0xFF1E3A5F),
                            cardBg = Color(0xFF07131E),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag("telemetry_interface_card")
                        )

                        val vpnBound = shizukuState.isVpnBound
                        MetricInfoCard(
                            label = "ROUTE",
                            value = if (vpnBound) "VPN Bound" else "Direct Net",
                            icon = Icons.Default.VpnKey,
                            iconTint = if (vpnBound) accentGreenNeon else Color(0xFFF59E0B),
                            valueColor = if (vpnBound) accentGreenNeon else Color(0xFFFBBF24),
                            borderColor = if (vpnBound) accentEmerald.copy(alpha = 0.65f) else Color(0xFF78350F),
                            cardBg = if (vpnBound) Color(0xFF061D17) else Color(0xFF161207),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag("telemetry_route_card")
                        )

                        val clientsCount = shizukuState.activeClientsCount
                        MetricInfoCard(
                            label = "CLIENTS",
                            value = "$clientsCount Active",
                            icon = Icons.Default.Devices,
                            iconTint = Color(0xFFF59E0B),
                            valueColor = if (clientsCount > 0) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                            borderColor = Color(0xFF1E3A5F),
                            cardBg = Color(0xFF07131E),
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .testTag("telemetry_clients_card")
                        )
                    }

                    // Transport Selector: Hotspot / USB / Bluetooth (GONE - kept active in background)
                    AnimatedVisibility(visible = false) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            DirectTransport.entries.forEach { transport ->
                                val selected = shizukuState.selectedTransport == transport
                                TransportOptionChip(
                                    transport = transport,
                                    selected = selected,
                                    isActive = isActive && selected,
                                    onClick = { onSelectTransport(transport) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }

            // 3. Compact Feature Highlight Cards: Zero Client | UDP & Games | Rootless TUN (GONE - features active in code)
            AnimatedVisibility(visible = false) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 600.dp)
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FeatureHighlightCard(
                        icon = Icons.Default.Bolt,
                        iconTint = accentGreenNeon,
                        iconCircleBg = Color(0xFF093626),
                        title = "Zero Client",
                        subtitle = "No Proxy Setup",
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                    FeatureHighlightCard(
                        icon = Icons.Default.SportsEsports,
                        iconTint = Color(0xFF38BDF8),
                        iconCircleBg = Color(0xFF0A2E46),
                        title = "UDP & Games",
                        subtitle = "Ultra Low Ping",
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                    FeatureHighlightCard(
                        icon = Icons.Default.Shield,
                        iconTint = Color(0xFF818CF8),
                        iconCircleBg = Color(0xFF1D1E42),
                        title = "Rootless TUN",
                        subtitle = "Direct Routing",
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                    )
                }
            }
        }
    }

    val bannersContent: @Composable () -> Unit = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 600.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (!isReady) {
                ShizukuStatusBanner(
                    shizukuState = shizukuState,
                    onOpenShizuku = onOpenShizuku,
                    onRequestPermission = onRequestPermission
                )
            }

            if (!shizukuState.errorMessage.isNullOrBlank()) {
                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("shizuku_error_banner"),
                    shape = RoundedCornerShape(10.dp),
                    color = Color(0xFF3A0A14).copy(alpha = 0.92f),
                    border = BorderStroke(1.dp, accentRed.copy(alpha = 0.55f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = shizukuState.errorMessage,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFFFFD6DD),
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss error",
                                tint = Color(0xFFFFB3C0),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    val primaryButtonAction: () -> Unit = {
        if (!isConnecting) {
            when {
                !shizukuState.isServiceRunning -> onOpenShizuku()
                !shizukuState.hasPermission -> onRequestPermission()
                else -> onToggleDirectRouting()
            }
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val isCompactHeight = maxHeight < 660.dp

        if (isCompactHeight) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, top = 56.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically)
            ) {
                AnimatedVisibility(visible = false) {
                    headerAndTelemetryContent()
                }

                CircularDirectSharingButton(
                    shizukuState = shizukuState,
                    onClick = primaryButtonAction
                )

                if (modeSwitcherSlot != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp)
                    ) {
                        modeSwitcherSlot()
                    }
                }

                if (autoDisconnectSlot != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 600.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        autoDisconnectSlot()
                    }
                }

                if (!isReady || !shizukuState.errorMessage.isNullOrBlank()) {
                    bannersContent()
                }
            }
        } else {
            // Top Telemetry Block hidden cleanly per user preference
            AnimatedVisibility(
                visible = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(start = 12.dp, end = 12.dp, top = 56.dp)
            ) {
                Box(contentAlignment = Alignment.TopCenter) {
                    headerAndTelemetryContent()
                }
            }

            // Center Circular Start / Stop Direct Sharing Button aligned inside the background circle
            Box(
                modifier = Modifier.align(Alignment.Center),
                contentAlignment = Alignment.Center
            ) {
                CircularDirectSharingButton(
                    shizukuState = shizukuState,
                    onClick = primaryButtonAction
                )
            }

            // 4. Mode Switcher Bar, Auto-Disconnect Timer & Shizuku status banner below the circle
            if (modeSwitcherSlot != null || autoDisconnectSlot != null || !isReady || !shizukuState.errorMessage.isNullOrBlank()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(
                            top = (maxHeight / 2) + 104.dp,
                            start = 20.dp,
                            end = 20.dp
                        ),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (modeSwitcherSlot != null) {
                        Box(modifier = Modifier.widthIn(max = 600.dp)) {
                            modeSwitcherSlot()
                        }
                    }

                    if (autoDisconnectSlot != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = 600.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            autoDisconnectSlot()
                        }
                    }

                    if (!isReady || !shizukuState.errorMessage.isNullOrBlank()) {
                        bannersContent()
                    }
                }
            }
        }
    }
}

@Composable
private fun CircularDirectSharingButton(
    shizukuState: ShizukuState,
    onClick: () -> Unit
) {
    val isActive = shizukuState.isDirectRoutingActive
    val isConnecting = shizukuState.isConnecting
    val isReady = shizukuState.isServiceRunning && shizukuState.hasPermission

    val infiniteTransition = rememberInfiniteTransition(label = "circ_direct_anim")

    val rotationAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(if (isConnecting) 2200 else 6000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "direct_rotation"
    )

    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = if (isActive) 1.07f else 1.03f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "direct_pulse"
    )

    val auraAlpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.78f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "direct_aura"
    )

    var elapsedSeconds by remember { mutableLongStateOf(0L) }
    val startedAt = shizukuState.startedAtMillis
    LaunchedEffect(isActive, startedAt) {
        if (isActive && startedAt != null) {
            while (true) {
                elapsedSeconds = ((System.currentTimeMillis() - startedAt) / 1000L).coerceAtLeast(0L)
                delay(1000L)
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

    val primaryGlow = when {
        isActive -> Color(0xFF1EE83B)
        else -> Color(0xFFFF2424)
    }
    val secondaryGlow = when {
        isActive -> Color(0xFF39FF5A)
        else -> Color(0xFFE01414)
    }
    val innerBg = when {
        isActive -> Color(0xFF020D04)
        else -> Color(0xFF0A0102)
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(190.dp)
    ) {
        // 1. Outer breathing radial aura
        Box(
            modifier = Modifier
                .size(190.dp)
                .scale(pulseScale)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        listOf(
                            primaryGlow.copy(alpha = auraAlpha * 0.48f),
                            Color.Transparent
                        )
                    )
                )
        )

        // 2. Rotating high-tech neon gradient ring
        Box(
            modifier = Modifier
                .size(164.dp)
                .rotate(rotationAngle)
                .clip(CircleShape)
                .background(
                    Brush.sweepGradient(
                        listOf(
                            primaryGlow,
                            secondaryGlow,
                            primaryGlow.copy(alpha = 0.65f),
                            Color.Transparent,
                            primaryGlow
                        )
                    )
                )
        )

        // 3. Inner dark obsidian bevel ring blended with wallpaper
        Box(
            modifier = Modifier
                .size(150.dp)
                .clip(CircleShape)
                .background(innerBg.copy(alpha = 0.80f))
                .border(
                    BorderStroke(1.dp, primaryGlow.copy(alpha = 0.55f)),
                    CircleShape
                )
        )

        // 4. Central Interactive Circular Button
        Surface(
            modifier = Modifier
                .size(136.dp)
                .clip(CircleShape)
                .clickable(enabled = !isConnecting) { onClick() }
                .testTag("shizuku_primary_action_button"),
            shape = CircleShape,
            color = if (isActive) Color(0xFF031206).copy(alpha = 0.78f) else Color(0xFF0D0202).copy(alpha = 0.78f),
            border = BorderStroke(
                width = if (isActive) 3.dp else 2.5.dp,
                brush = Brush.linearGradient(
                    listOf(primaryGlow, secondaryGlow, primaryGlow)
                )
            ),
            tonalElevation = 0.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                when {
                    isConnecting -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(34.dp),
                            color = Color(0xFFFF4D4D),
                            strokeWidth = 3.dp
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "STARTING",
                            fontWeight = FontWeight.Black,
                            fontSize = 11.5.sp,
                            letterSpacing = 1.2.sp,
                            color = Color(0xFFFFE5E5)
                        )
                    }
                    isActive -> {
                        Surface(
                            modifier = Modifier.size(40.dp),
                            shape = CircleShape,
                            color = Color(0xFF1EE83B).copy(alpha = 0.20f),
                            border = BorderStroke(1.4.dp, Color(0xFF39FF5A).copy(alpha = 0.75f))
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Stop,
                                    contentDescription = "Stop Direct Sharing",
                                    tint = Color(0xFF39FF5A),
                                    modifier = Modifier.size(26.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(5.dp))
                        Text(
                            text = "STOP DIRECT",
                            fontWeight = FontWeight.Black,
                            fontSize = 11.5.sp,
                            letterSpacing = 1.2.sp,
                            color = Color(0xFFD6FFE0)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = timerText,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFB9F6CA)
                        )
                    }
                    isReady -> {
                        Icon(
                            imageVector = Icons.Default.Bolt,
                            contentDescription = "Start Direct Sharing",
                            tint = Color(0xFFFF3333),
                            modifier = Modifier.size(42.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "START",
                            fontWeight = FontWeight.Black,
                            fontSize = 13.5.sp,
                            letterSpacing = 1.5.sp,
                            color = Color(0xFFFFE5E5)
                        )
                        Text(
                            text = "DIRECT",
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 1.2.sp,
                            color = Color(0xFFFF9999)
                        )
                    }
                    shizukuState.isServiceRunning -> {
                        Icon(
                            imageVector = Icons.Default.LockOpen,
                            contentDescription = "Grant Permission",
                            tint = Color(0xFFFF3333),
                            modifier = Modifier.size(38.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "ALLOW",
                            fontWeight = FontWeight.Black,
                            fontSize = 12.5.sp,
                            letterSpacing = 1.2.sp,
                            color = Color(0xFFFFE5E5)
                        )
                        Text(
                            text = "ACCESS",
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFFF9999)
                        )
                    }
                    else -> {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = "Open Service",
                            tint = Color(0xFFFF3333),
                            modifier = Modifier.size(38.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "DIRECT",
                            fontWeight = FontWeight.Black,
                            fontSize = 12.sp,
                            letterSpacing = 1.2.sp,
                            color = Color(0xFFFFE5E5)
                        )
                        Text(
                            text = "TAP TO OPEN",
                            fontSize = 8.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFFF9999)
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun DirectStatusBadgePill(shizukuState: ShizukuState) {
    val (label, bg, border, textColor, dotColor) = when {
        shizukuState.isConnecting -> FiveTuple(
            "CONNECTING",
            Color(0xFF083344).copy(alpha = 0.9f),
            Color(0xFF22D3EE).copy(alpha = 0.8f),
            Color(0xFFA5F3FC),
            Color(0xFF22D3EE)
        )
        shizukuState.isDirectRoutingActive -> FiveTuple(
            "DIRECT",
            Color(0xFF064E3B).copy(alpha = 0.85f),
            Color(0xFF10B981).copy(alpha = 0.75f),
            Color(0xFF4ADE80),
            Color(0xFF22FF88)
        )
        shizukuState.isServiceRunning && shizukuState.hasPermission -> FiveTuple(
            "READY",
            Color(0xFF083344).copy(alpha = 0.85f),
            Color(0xFF22D3EE).copy(alpha = 0.65f),
            Color(0xFFA5F3FC),
            Color(0xFF22D3EE)
        )
        shizukuState.isServiceRunning -> FiveTuple(
            "NEED PERM",
            Color(0xFF451A03).copy(alpha = 0.85f),
            Color(0xFFF59E0B).copy(alpha = 0.65f),
            Color(0xFFFDE68A),
            Color(0xFFF59E0B)
        )
        else -> FiveTuple(
            "SERVICE OFF",
            Color(0xFF2B0A13).copy(alpha = 0.9f),
            Color(0xFFFF3B5C).copy(alpha = 0.55f),
            Color(0xFFFFB3C0),
            Color(0xFFFF3B5C)
        )
    }

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = bg,
        border = BorderStroke(1.dp, border),
        modifier = Modifier.testTag("shizuku_status_badge")
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                fontSize = 9.5.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = 0.5.sp,
                color = textColor
            )
        }
    }
}

@Composable
private fun ShizukuStatusBanner(
    shizukuState: ShizukuState,
    onOpenShizuku: () -> Unit,
    onRequestPermission: () -> Unit
) {
    val bgColor = if (shizukuState.isServiceRunning) {
        Color(0xFF331B06).copy(alpha = 0.85f)
    } else {
        Color(0xFF240912).copy(alpha = 0.88f)
    }
    val borderColor = if (shizukuState.isServiceRunning) {
        Color(0xFFF59E0B).copy(alpha = 0.6f)
    } else {
        Color(0xFFFF3B5C).copy(alpha = 0.55f)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("shizuku_banner_card"),
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = when {
                        shizukuState.isServiceRunning -> "Permission Needed"
                        !shizukuState.isInstalled -> "Service Not Installed"
                        else -> "Service Stopped"
                    },
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = when {
                        shizukuState.isServiceRunning -> "Tap Allow for rootless TUN routing"
                        !shizukuState.isInstalled -> "Install & start via Wireless Debugging"
                        else -> "Start service via Wireless Debugging"
                    },
                    fontSize = 10.5.sp,
                    color = Color(0xFFCBD5E1),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (!shizukuState.isServiceRunning) {
                Button(
                    onClick = onOpenShizuku,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("open_shizuku_button"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF00E5FF),
                        contentColor = Color(0xFF04141D)
                    )
                ) {
                    Text(
                        text = if (shizukuState.isInstalled) "Open" else "Install",
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 11.5.sp
                    )
                }
            } else if (!shizukuState.hasPermission) {
                Button(
                    onClick = onRequestPermission,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("banner_grant_shizuku_button"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFF59E0B),
                        contentColor = Color(0xFF1A0B02)
                    )
                ) {
                    Text(
                        text = "Allow",
                        fontWeight = FontWeight.ExtraBold,
                        fontSize = 11.5.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun SpeedTelemetryCard(
    title: String,
    speedText: String,
    totalText: String,
    icon: ImageVector,
    accentColor: Color,
    badgeBg: Color,
    cardBg: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = cardBg,
        border = BorderStroke(1.1.dp, accentColor.copy(alpha = 0.6f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Surface(
                modifier = Modifier.size(32.dp),
                shape = CircleShape,
                color = badgeBg
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        tint = accentColor,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    text = title,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.7.sp,
                    color = Color(0xFF94A3B8)
                )
                Text(
                    text = speedText,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = accentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = totalText,
                    fontSize = 9.5.sp,
                    color = Color(0xFF64748B),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun MetricInfoCard(
    label: String,
    value: String,
    icon: ImageVector,
    iconTint: Color,
    valueColor: Color,
    borderColor: Color,
    cardBg: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = cardBg,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 7.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(12.dp)
                )
                Text(
                    text = label,
                    fontSize = 8.5.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = 0.5.sp,
                    color = Color(0xFF94A3B8),
                    maxLines = 1
                )
            }
            Text(
                text = value,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.ExtraBold,
                color = valueColor,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TransportOptionChip(
    transport: DirectTransport,
    selected: Boolean,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val icon = when (transport) {
        DirectTransport.WIFI_HOTSPOT -> Icons.Default.Wifi
        DirectTransport.USB_CABLE -> Icons.Default.Usb
        DirectTransport.BLUETOOTH -> Icons.Default.Bluetooth
    }
    val accent = if (isActive) Color(0xFF22FF88) else Color(0xFF22D3EE)

    Surface(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(11.dp))
            .clickable { onClick() }
            .testTag("transport_${transport.name.lowercase()}"),
        shape = RoundedCornerShape(11.dp),
        color = if (selected) Color(0xFF0A202D) else Color(0xFF07111A),
        border = BorderStroke(
            width = if (selected) 1.3.dp else 1.dp,
            color = if (selected) accent.copy(alpha = 0.85f) else Color(0xFF1E293B)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = transport.label,
                tint = if (selected) accent else Color(0xFF94A3B8),
                modifier = Modifier.size(14.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = when (transport) {
                    DirectTransport.WIFI_HOTSPOT -> "Hotspot"
                    DirectTransport.USB_CABLE -> "USB"
                    DirectTransport.BLUETOOTH -> "Bluetooth"
                },
                fontSize = 11.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = if (selected) Color(0xFFE0F2FE) else Color(0xFF94A3B8),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun FeatureHighlightCard(
    icon: ImageVector,
    iconTint: Color,
    iconCircleBg: Color,
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = Color(0xFF08131E).copy(alpha = 0.94f),
        border = BorderStroke(1.dp, Color(0xFF1E3A5F).copy(alpha = 0.65f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Surface(
                modifier = Modifier.size(28.dp),
                shape = CircleShape,
                color = iconCircleBg
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
            Text(
                text = title,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFFF8FAFC),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                fontSize = 9.5.sp,
                color = Color(0xFF64748B),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun DirectRoutingGuideDialog(onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                shape = RoundedCornerShape(22.dp),
                color = Color(0xFF061018),
                border = BorderStroke(1.dp, Color(0xFF22D3EE).copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "دليل الاستخدام — المباشر (VPN Bound)",
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFF8FAFC),
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("close_direct_guide_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "إغلاق الدليل",
                                tint = Color(0xFF94A3B8)
                            )
                        }
                    }

                    GuideStepRow(
                        "1",
                        "تثبيت وتشغيل خدمة التوجيه",
                        "افتح تطبيق الخدمة المساعدة وقم بتشغيل الخدمة عبر التصحيح اللاسلكي (Wireless Debugging) في خيارات المطور أو عبر كابل USB."
                    )
                    GuideStepRow(
                        "2",
                        "تشغيل تطبيق الـ VPN أولاً",
                        "قم بتشغيل تطبيق الـ VPN على هاتفك وتأكد من ظهور ROUTE: VPN Bound قبل بدء المشاركة."
                    )
                    GuideStepRow(
                        "3",
                        "منح صلاحية التوجيه المباشر",
                        "ارجع إلى تطبيق KHA-PRO واضغط على (Allow) لتفعيل التوجيه المباشر بدون روت."
                    )
                    GuideStepRow(
                        "4",
                        "تشغيل نقطة الاتصال والبدء بدون بروكسي",
                        "اختر Hotspot أو USB أو Bluetooth ثم اضغط Start Direct Sharing — سيتم تشغيل البث تلقائياً وتتصل الأجهزة الأخرى عبر الـ VPN بدون أي إعدادات بروكسي."
                    )

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("developer_credit_card"),
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFF0A1D29),
                        border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.45f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = "تطوير وبرمجة: خالد (Khaled)",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF6EE7B7)
                            )
                            Text(
                                text = "تطبيق KHA-PRO لمشاركة الإنترنت والـ VPN بدون روت وبدون بروكسي",
                                fontSize = 11.sp,
                                color = Color(0xFFCBD5E1)
                            )
                        }
                    }

                    Button(
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("guide_got_it_button"),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF059669),
                            contentColor = Color.White
                        )
                    ) {
                        Text("فهمت", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun GuideStepRow(step: String, title: String, desc: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top
    ) {
        Surface(
            modifier = Modifier.size(26.dp),
            shape = CircleShape,
            color = Color(0xFF0A2434),
            border = BorderStroke(1.dp, Color(0xFF22D3EE).copy(alpha = 0.55f))
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = step,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF22D3EE)
                )
            }
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(text = title, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF8FAFC))
            Text(text = desc, fontSize = 12.sp, color = Color(0xFFCBD5E1))
        }
    }
}

private data class FiveTuple<A, B, C, D, E>(
    val first: A,
    val second: B,
    val third: C,
    val fourth: D,
    val fifth: E
)
