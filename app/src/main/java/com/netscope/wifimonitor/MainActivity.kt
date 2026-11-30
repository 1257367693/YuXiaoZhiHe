package com.netscope.wifimonitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import com.netscope.wifimonitor.service.TrafficService
import com.netscope.wifimonitor.ui.MainScreen
import com.netscope.wifimonitor.ui.theme.NetScopeTheme

class MainActivity : ComponentActivity() {

    private val viewModel: NetScopeViewModel by viewModels()
    private val adbViewModel: AdbViewModel by viewModels()
    private val toolViewModel: ToolViewModel by viewModels()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshConnection()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }

        startMonitorService()

        setContent {
            NetScopeTheme {
                MainScreen(viewModel, adbViewModel, toolViewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshConnection()
        // 首帧渲染完成前 SharedFlow 可能尚无订阅者，此次 emit 会被丢弃；
        // 稍后补一次，确保权限变更（例如刚从系统设置返回）后能立即生效。
        window.decorView.postDelayed({ viewModel.refreshConnection() }, 800L)
    }

    private fun requiredPermissions(): List<String> {
        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions
    }

    private fun startMonitorService() {
        runCatching {
            ContextCompat.startForegroundService(
                this,
                Intent(this, TrafficService::class.java)
            )
        }
    }
}
