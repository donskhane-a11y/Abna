package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.LayoutDirection
import com.example.ads.WortiseAdManager
import com.example.ui.screens.HomeScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.util.NetworkUtils
import com.example.viewmodel.VpnShareViewModel
import com.wortise.ads.WortiseSdk

class MainActivity : ComponentActivity() {

    private val viewModel: VpnShareViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!WortiseSdk.isInitialized) {
            WortiseAdManager.initialize(this)
        }
        WortiseAdManager.attachActivity(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        setContent {
            MyApplicationTheme(darkTheme = true) {
                MainAppContent(
                    viewModel = viewModel,
                    onShowConnectInterstitial = {
                        WortiseAdManager.showInterstitialIfAvailable(this@MainActivity)
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        WortiseAdManager.onActivityStarted(this)
    }

    override fun onDestroy() {
        WortiseAdManager.detachActivity(this)
        super.onDestroy()
    }
}

@Composable
fun MainAppContent(
    viewModel: VpnShareViewModel,
    onShowConnectInterstitial: () -> Unit = {}
) {
    val context = LocalContext.current
    val serverState by viewModel.serverState.collectAsState()
    val shizukuState by viewModel.shizukuState.collectAsState()
    val isAnyConnected = serverState.isRunning || shizukuState.isDirectRoutingActive
    val permissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val wifiPerm = NetworkUtils.requiredWifiDirectPermission()
        if (results[wifiPerm] == true) {
            viewModel.refreshNetwork()
        }
    }

    LaunchedEffect(Unit) {
        if (!NetworkUtils.hasWifiDirectPermissions(context)) {
            permissionsLauncher.launch(NetworkUtils.requiredStartupPermissions())
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            permissionsLauncher.launch(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS))
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            // Dynamic Full-Screen Wallpaper: Red Shield in Standby, Green Shield when Connected
            Crossfade(
                targetState = isAnyConnected,
                animationSpec = tween(durationMillis = 400),
                label = "bg_transition"
            ) { isConnected ->
                Image(
                    painter = painterResource(
                        id = if (isConnected) R.drawable.bg_cyber_connected else R.drawable.bg_cyber_network
                    ),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    alignment = Alignment.Center,
                    contentScale = ContentScale.Crop
                )
            }

            // Subtle dark tint overlay matched to active state for crisp contrast
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        if (isAnyConnected) {
                            Color(0xFF020B05).copy(alpha = 0.14f)
                        } else {
                            Color(0xFF090204).copy(alpha = 0.14f)
                        }
                    )
            )

            Scaffold(
                containerColor = Color.Transparent,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                modifier = Modifier.fillMaxSize()
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    HomeScreen(
                        viewModel = viewModel,
                        onShowConnectInterstitial = onShowConnectInterstitial
                    )
                }
            }
        }
    }
}
