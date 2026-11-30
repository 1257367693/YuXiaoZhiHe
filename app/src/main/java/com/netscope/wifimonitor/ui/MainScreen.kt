package com.netscope.wifimonitor.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netscope.wifimonitor.AdbViewModel
import com.netscope.wifimonitor.NetScopeViewModel
import com.netscope.wifimonitor.ToolViewModel
import com.netscope.wifimonitor.data.LanDevice

private val TAB_TITLES = listOf("连接", "流量", "设备")

@Composable
fun MainScreen(
    viewModel: NetScopeViewModel,
    adbViewModel: AdbViewModel,
    toolViewModel: ToolViewModel
) {
    var tab by rememberSaveable { mutableStateOf(0) }
    var managedDevice by remember { mutableStateOf<LanDevice?>(null) }

    val connection by viewModel.connection.collectAsStateWithLifecycle()
    val traffic by viewModel.traffic.collectAsStateWithLifecycle()
    val scanState by viewModel.scanState.collectAsStateWithLifecycle()

    val target = managedDevice
    if (target != null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            FileBrowserScreen(
                host = target.ip,
                port = 5555,
                viewModel = adbViewModel,
                onBack = {
                    adbViewModel.disconnect()
                    managedDevice = null
                }
            )
        }
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Text(
            text = "与晓之盒",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 14.dp, bottom = 10.dp)
        )

        TabRow(
            selectedTabIndex = tab,
            containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.primary,
            divider = {}
        ) {
            TAB_TITLES.forEachIndexed { index, title ->
                Tab(
                    selected = tab == index,
                    onClick = { tab = index },
                    text = { Text(title, style = MaterialTheme.typography.labelLarge) }
                )
            }
        }

        AnimatedContent(
            targetState = tab,
            modifier = Modifier.weight(1f),
            transitionSpec = {
                val direction = if (targetState > initialState) 1 else -1
                (
                    slideInHorizontally(
                        animationSpec = tween(280),
                        initialOffsetX = { width -> direction * width / 7 }
                    ) + fadeIn(tween(220))
                    ).togetherWith(
                    slideOutHorizontally(
                        animationSpec = tween(220),
                        targetOffsetX = { width -> -direction * width / 9 }
                    ) + fadeOut(tween(160))
                ).using(SizeTransform(clip = false))
            },
            label = "tabContent"
        ) { index ->
            when (index) {
                0 -> ConnectionScreen(
                    connection = connection,
                    onRefresh = viewModel::refreshConnection
                )

                1 -> TrafficScreen(
                    snapshot = traffic,
                    toolViewModel = toolViewModel
                )

                else -> DevicesScreen(
                    state = scanState,
                    localIp = connection.primaryIpv4,
                    onScan = viewModel::startScan,
                    onManage = { managedDevice = it }
                )
            }
        }
    }
}
