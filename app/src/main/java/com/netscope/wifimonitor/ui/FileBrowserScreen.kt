package com.netscope.wifimonitor.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.netscope.wifimonitor.AdbPhase
import com.netscope.wifimonitor.AdbUiState
import com.netscope.wifimonitor.AdbViewModel
import com.netscope.wifimonitor.adb.RemoteFile
import com.netscope.wifimonitor.data.Fmt

/**
 * ADB 文件管理界面。
 *
 * 首次连接时设备会弹出「允许 USB 调试吗」，需要在电视/盒子上用遥控器确认，
 * 因此连接阶段会长时间停留在「等待授权」状态，这属于正常流程。
 */
@Composable
fun FileBrowserScreen(
    host: String,
    port: Int,
    viewModel: AdbViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    val uploadLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) viewModel.upload(uris) }

    val installLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(viewModel::installApk) }

    var showNewFolder by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<RemoteFile?>(null) }

    LaunchedEffect(host, port) { viewModel.connect(host, port) }

    Column(modifier = Modifier.fillMaxSize()) {

        Header(host, state, onBack)

        if (state.busy != null) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        state.message?.let { text ->
            NoticeBar(text = text, onDismiss = viewModel::clearMessage)
        }

        when (val phase = state.phase) {
            is AdbPhase.Idle, is AdbPhase.Connecting -> ConnectingPanel(phase)
            is AdbPhase.Failed -> FailedPanel(
                reason = phase.reason,
                onRetry = { viewModel.retry(host, port) }
            )

            is AdbPhase.Connected -> {
                ActionBar(
                    busy = state.busy,
                    onUpload = { uploadLauncher.launch(arrayOf("*/*")) },
                    onInstall = {
                        installLauncher.launch(arrayOf("application/vnd.android.package-archive"))
                    },
                    onNewFolder = { showNewFolder = true },
                    onUp = viewModel::goUp,
                    onRefresh = viewModel::refresh
                )

                if (state.entries.isEmpty() && !state.loading) {
                    EmptyHint(state.path)
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(state.entries, key = { it.path }) { entry ->
                            FileRow(
                                entry = entry,
                                onOpen = {
                                    if (entry.isDirectory) viewModel.listPath(entry.path)
                                },
                                onDownload = { viewModel.download(entry) },
                                onDelete = { pendingDelete = entry }
                            )
                        }
                        item { Spacer(Modifier.height(24.dp)) }
                    }
                }
            }
        }
    }

    if (showNewFolder) {
        NewFolderDialog(
            onDismiss = { showNewFolder = false },
            onConfirm = { name ->
                showNewFolder = false
                viewModel.createDirectory(name)
            }
        )
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除确认") },
            text = {
                Text(
                    if (target.isDirectory) "将删除文件夹「${target.name}」及其全部内容，且不可恢复。"
                    else "将删除文件「${target.name}」，且不可恢复。"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        viewModel.delete(target)
                        pendingDelete = null
                    }
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            }
        )
    }
}

// ------------------------------------------------------------------ 子组件

@Composable
private fun Header(host: String, state: AdbUiState, onBack: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            val model = (state.phase as? AdbPhase.Connected)?.model
            Text(
                text = model ?: "ADB 文件管理",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = if (state.phase is AdbPhase.Connected) state.path else host,
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        TextButton(onClick = onBack) { Text("返回") }
    }
    Divider()
}

@Composable
private fun ConnectingPanel(phase: AdbPhase) {
    val hint = (phase as? AdbPhase.Connecting)?.hint ?: "正在准备连接…"
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(20.dp))
        Text(
            text = hint,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground
        )
        Spacer(Modifier.height(12.dp))
        Text(
            text = "如果电视屏幕上弹出「允许 USB 调试吗」，请用遥控器选择「允许」并勾选" +
                "「一律允许使用这台计算机进行调试」。首次连接需要这一步，之后会自动通过。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FailedPanel(reason: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp)
    ) {
        SectionCard(title = "连接失败") {
            Text(
                text = reason,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "常见原因：\n" +
                    "· 电视未开启「开发者选项 → USB 调试」或「网络调试」\n" +
                    "· 端口不是 5555（部分固件使用 5555 以外的端口）\n" +
                    "· 电视与本机不在同一网段，或路由器开启了 AP 隔离\n" +
                    "· 授权弹窗被忽略或误点了「拒绝」",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(14.dp))
            TextButton(onClick = onRetry) { Text("重新连接") }
        }
    }
}

@Composable
private fun ActionBar(
    busy: String?,
    onUpload: () -> Unit,
    onInstall: () -> Unit,
    onNewFolder: () -> Unit,
    onUp: () -> Unit,
    onRefresh: () -> Unit
) {
    val enabled = busy == null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onUpload, enabled = enabled) { Text("上传") }
        TextButton(onClick = onInstall, enabled = enabled) { Text("装 APK") }
        TextButton(onClick = onNewFolder, enabled = enabled) { Text("新建") }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onUp, enabled = enabled) { Text("上级") }
        TextButton(onClick = onRefresh, enabled = enabled) { Text("刷新") }
    }
    busy?.let {
        Text(
            text = it,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
    }
    Divider()
}

@Composable
private fun FileRow(
    entry: RemoteFile,
    onOpen: () -> Unit,
    onDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = entry.isDirectory, onClick = onOpen)
                .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.name,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = buildString {
                        append(if (entry.isDirectory) "文件夹" else Fmt.bytes(entry.size))
                        if (entry.modifiedAt > 0) {
                            append(" · ")
                            append(Fmt.dateTime(entry.modifiedAt))
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!entry.isDirectory) {
                TextButton(onClick = onDownload) { Text("下载", style = MaterialTheme.typography.labelMedium) }
            }
            TextButton(onClick = onDelete) { Text("删除", style = MaterialTheme.typography.labelMedium) }
        }
        Divider()
    }
}

@Composable
private fun NoticeBar(text: String, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = onDismiss) { Text("知道了") }
        }
    }
}

@Composable
private fun EmptyHint(path: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "该目录为空\n$path",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun NewFolderDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建文件夹") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("文件夹名称") },
                singleLine = true,
                keyboardOptions = KeyboardOptions.Default
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank()
            ) { Text("创建") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
