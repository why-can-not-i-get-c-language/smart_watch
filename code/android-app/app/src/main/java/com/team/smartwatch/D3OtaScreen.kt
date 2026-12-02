package com.team.smartwatch

import android.provider.OpenableColumns
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private enum class OtaConfirmation(val title: String) {
    TRANSFER("发送固件到手表"), INSTALL("安装并重启手表"), ABORT("中止手表上的升级任务"),
}

@Composable
internal fun D3OtaScreen(
    watch: D3Watch?, store: D3FeatureStore, linking: Boolean, onReconnect: () -> Unit,
    onBack: () -> Unit, modifier: Modifier,
) {
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<String?>(null) }
    var reading by remember { mutableStateOf(false) }
    var pickingFor by remember { mutableStateOf<String?>(null) }
    var confirm by remember(watch) { mutableStateOf<OtaConfirmation?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val uid = pickingFor
        pickingFor = null
        if (uri != null && uid != null) {
            reading = true
            message = null
            scope.launch {
                try {
                    val selected = withContext(Dispatchers.IO) {
                        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        } ?: "升级文件"
                        val image = resolver.openInputStream(uri)?.use(::readOtaFile)
                            ?: error("无法读取文件")
                        D3OtaSelection(uid, image, name)
                    }
                    store.otaFile = selected
                    message = "本地文件校验通过"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    message = error.message ?: "读取升级文件失败"
                } finally {
                    reading = false
                }
            }
        }
    }
    LaunchedEffect(watch) {
        if (watch != null && watch.awaitFeatureReady()) watch.queryOtaAvailability()
    }
    DisposableEffect(watch) {
        onDispose { watch?.pauseOtaOperation() }
    }
    val identity = watch?.identity
    val file = store.otaFile?.takeIf { it.uid == identity?.uid } ?: store.otaFile?.takeIf { identity == null }
    val remote = watch?.ota
    val busy = watch?.otaBusy == true
    val ready = linking && identity != null && watch?.canInteract == true && !reading && !busy
    val currentMatches = file != null && remote?.manifest?.bytes?.contentEquals(file.image.header.bytes) == true
    val installing = store.otaInstall
    val installationPending = installing != null
    var elapsed by remember(installing) { mutableStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(installing, linking) {
        if (installing == null) return@LaunchedEffect
        while (SystemClock.elapsedRealtime() < installing.reconnectUntil) {
            delay(if (linking) 1000L else 1800L)
            elapsed = SystemClock.elapsedRealtime()
            if (!linking && elapsed < installing.reconnectUntil) onReconnect()
        }
        elapsed = SystemClock.elapsedRealtime()
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack) { Text("返回设备详情") }
        Text("手表升级", style = MaterialTheme.typography.headlineMedium)
        identity?.let { Text("已安装固件 · ${it.firmware}") }
        if (!linking) {
            Text(when {
                installing == null -> "请先连接手表"
                elapsed < installing.reconnectUntil -> "等待手表重启并自动重连"
                else -> "重连等待已结束 · 安装结果待确认"
            })
            OutlinedButton(onClick = onReconnect) { Text("重新连接") }
        }
        watch?.let { Text(it.otaMessage) }
        if (linking && installing != null && elapsed >= installing.reconnectUntil)
            Text("自动核对时间已结束 · 可重新连接并查询")
        remote?.let { data ->
            Text("手表状态 · ${data.statusLabel}")
            if (data.reason != 0) Text(data.reasonLabel)
            if (data.lastError != 0L) Text("手表报告错误 ${data.lastError}")
            data.manifest?.let { held ->
                Text("手表认领的镜像 · ${held.firmware}（${held.versionCode}）")
                Text("已确认 ${data.confirmed} / ${held.size} 字节")
            }
            if (data.has(OTA_RECEIVE)) {
                Text("同次供电续传 ${if (data.has(OTA_LINK_RESUME)) "可用" else "不可用"} · 掉电续传 ${if (data.has(OTA_POWER_RESUME)) "可用" else "不可用"}")
            }
        }
        OutlinedButton(enabled = ready, onClick = { watch?.queryOtaAvailability() }) { Text("查询升级能力") }
        if (remote?.has(OTA_RECEIVE) == true) {
            OutlinedButton(enabled = ready && !installationPending, onClick = {
                pickingFor = identity?.uid
                pick.launch(arrayOf("application/octet-stream", "*/*"))
            }) { Text("选择 .swota 固件") }
        }
        message?.let { Text(it) }
        file?.let { selected ->
            Text("${selected.name} · ${selected.image.header.firmware}")
            Text("版本号 ${selected.image.header.versionCode} · ${selected.image.header.size} 字节")
            if (remote?.has(OTA_RECEIVE) == true && (remote.manifest == null || currentMatches) && remote.state in 1..4) {
                OutlinedButton(enabled = ready && !installationPending, onClick = { confirm = OtaConfirmation.TRANSFER }) {
                    Text(if (remote.manifest == null) "传输并校验" else "继续传输或校验")
                }
            }
            if (remote?.has(OTA_INSTALL) == true && remote.state == 5 && currentMatches) {
                OutlinedButton(enabled = ready && !installationPending && remote.reason == 0,
                    onClick = { confirm = OtaConfirmation.INSTALL }) { Text("安装并重启") }
            }
        }
        if (remote?.manifest != null && remote.has(OTA_RECEIVE) && remote.state in listOf(2, 3, 4, 5, 9)) {
            OutlinedButton(enabled = ready, onClick = { confirm = OtaConfirmation.ABORT }) { Text("中止升级任务") }
        }
        if (busy) OutlinedButton(onClick = { watch?.pauseOtaOperation() }) { Text("暂停手机操作") }
    }
    confirm?.let { action ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text(action.title) },
            text = { Text(when (action) {
                OtaConfirmation.TRANSFER -> "传输后在手表上校验文件，进度以手表确认的字节数为准。"
                OtaConfirmation.INSTALL -> "手表会重启。重新连接后查询实际版本和升级结果。"
                OtaConfirmation.ABORT -> "手表将释放当前认领的镜像，本次升级进度会丢失。"
            }) },
            confirmButton = {
                TextButton(enabled = ready, onClick = {
                    confirm = null
                    when (action) {
                        OtaConfirmation.TRANSFER -> file?.let { watch?.transferOta(it) }
                        OtaConfirmation.INSTALL -> file?.let { watch?.installOta(it) }
                        OtaConfirmation.ABORT -> remote?.manifest?.let { watch?.abortOta(it) }
                    }
                }) { Text("确认") }
            }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("返回") } })
    }
}
