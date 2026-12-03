package com.team.smartwatch

import android.Manifest

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
internal fun FallSosScreen(
    model: FallSosViewModel,
    connection: Connection,
    onBack: () -> Unit,
    onConnection: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var editingContact by rememberSaveable { mutableStateOf(false) }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    if (editingContact) {
        EmergencyContactScreen(model, onBack = { editingContact = false }, modifier = modifier)
        return
    }
    if (showHistory) {
        SosHistoryScreen(model, connection, onBack = { showHistory = false }, modifier = modifier)
        return
    }
    var notificationEnabled by remember { mutableStateOf(SosNotification.isEnabled(context)) }
    var askedNotification by rememberSaveable { mutableStateOf(false) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        notificationEnabled = SosNotification.isEnabled(context)
    }
    val notificationSettings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        notificationEnabled = SosNotification.isEnabled(context)
    }
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedButton(onClick = onBack) { Text("返回首页") }
        Text("跌倒 SOS", style = MaterialTheme.typography.headlineMedium)
        Text("模拟手表事件 · 演示倒计时 10 秒", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("紧急联系人：${model.contacts.size} 位")
        Text("自动群发短信（模拟）：${if (model.autoEscalationEnabled) "已启用" else "未启用"}")
        OutlinedButton(onClick = { model.resetContactDraft(); editingContact = true }) { Text("紧急联系人设置") }
        OutlinedButton(onClick = { showHistory = true }) { Text("查看求助记录") }
        Text(if (notificationEnabled) "SOS 系统通知已允许" else "SOS 系统通知未开启")
        OutlinedButton(onClick = {
            if (Build.VERSION.SDK_INT >= 33 && !askedNotification &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                askedNotification = true
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                val settings = if (Build.VERSION.SDK_INT >= 26) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                } else {
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
                }
                notificationSettings.launch(settings)
            }
        }) { Text(if (notificationEnabled) "系统通知设置" else "开启 SOS 通知") }
        SosLocationPermission()
        if (model.locating) Text("正在获取本次求助的位置…")
        if (model.loading) Text("正在恢复求助记录…")
        else if (!model.ready && model.storageError == null) Text("正在保存求助记录…")
        model.storageError?.let { Text(it) }
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (model.awaitingResync) "手表事件状态待同步" else model.stage?.label ?: "暂无求助事件",
                    style = MaterialTheme.typography.titleLarge,
                )
                model.eventId?.let { Text("模拟事件 #$it") }
                if (model.stage == FallEventStage.COUNTDOWN && !model.awaitingResync) {
                    Text("${model.seconds} 秒", style = MaterialTheme.typography.headlineMedium)
                    OutlinedButton(
                        onClick = model::simulateWatchCancel,
                        enabled = model.ready && connection == Connection.SYNCED,
                    ) { Text("模拟手表取消") }
                }
                Text(model.message)
                model.phoneAction?.let {
                    Text("手机操作：模拟打开${it}页")
                    Text("接收方送达：未知")
                }
                Text("手动页面操作次数：${model.operationCount}")
            }
        }
        if (model.stage == FallEventStage.REQUESTED || model.smsAttempts > 0) {
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("SOS 短信 · 模拟", style = MaterialTheme.typography.titleMedium)
                    Text(model.smsMessage)
                    Text("本事件短信批次：${model.smsAttempts}")
                    Text("接收方送达：未知")
                    model.smsSnapshot?.let {
                        Text("本批收件人：${model.smsRecipients.size} 位")
                        model.smsRecipients.forEach { recipient -> Text("${recipient.name} · ${recipient.maskedPhone}") }
                        Text(it.body, style = MaterialTheme.typography.bodySmall)
                    }
                    if (model.smsStage == SmsStage.FAILED) {
                        OutlinedButton(onClick = model::retrySms, enabled = model.canRetrySms) { Text("手动重试短信（模拟）") }
                    }
                    if (model.smsStage == SmsStage.UNKNOWN) Text("发送结果未知，不自动补发；需人工核查。")
                }
            }
        }
        if (model.stage == FallEventStage.REQUESTED && !model.awaitingResync) {
            if (!model.automaticSmsForEvent) {
                OutlinedButton(onClick = { model.confirmAndOpenSms() }, enabled = model.canConfirm) {
                    Text("确认并模拟打开短信页")
                }
                if (model.phoneAction == "短信" && !model.locating) {
                    Text(model.smsBody, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (model.awaitingResync) {
            OutlinedButton(
                onClick = { model.resynchronize(cancelled = false) },
                enabled = model.ready && connection == Connection.SYNCED,
            ) { Text("模拟同步已发起阶段") }
            OutlinedButton(
                onClick = { model.resynchronize(cancelled = true) },
                enabled = model.ready && connection == Connection.SYNCED,
            ) { Text("模拟同步已取消阶段") }
        }
        OutlinedButton(onClick = model::simulateFall, enabled = model.canStart) { Text("模拟疑似跌倒") }
        OutlinedButton(onClick = model::simulateManualSos, enabled = model.canStart) { Text("模拟手表 SOS") }
        OutlinedButton(onClick = model::replayEvent, enabled = model.ready && model.eventId != null && connection == Connection.SYNCED) {
            Text("模拟重复事件")
        }
        OutlinedButton(onClick = onConnection) { Text("设备连接") }
        Text("短信演示结果：${model.smsDemoResult.label}")
        OutlinedButton(onClick = model::nextSmsResult, enabled = model.smsStage != SmsStage.SENDING) {
            Text("切换短信演示结果")
        }
        if (connection != Connection.SYNCED) Text("请先完成模拟设备连接与状态同步。")
        Text(
            "本页短信为模拟。真表的跌倒识别、振动和取消由手表完成。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun SosLocationPermission(demonstration: Boolean = true) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(hasSosLocationPermission(context)) }
    var checking by remember { mutableStateOf(false) }
    var checkMessage by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        allowed = hasSosLocationPermission(context)
        checkMessage = null
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        allowed = hasSosLocationPermission(context)
        checkMessage = null
    }
    Text(if (allowed) "SOS 手机定位权限：已允许" else "SOS 手机定位权限：未允许")
    Text(if (demonstration) "模拟群发预览会显示本次获取的手机位置。" else "手表确认求助后，短信会附上本次取得的手机位置。")
    OutlinedButton(enabled = !allowed, onClick = { request.launch(sosLocationPermissions()) }) {
        Text("允许 SOS 附带手机位置")
    }
    OutlinedButton(onClick = {
        settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)))
    }) { Text("管理 SOS 定位权限") }
    OutlinedButton(enabled = !checking, onClick = {
        checking = true
        checkMessage = null
        scope.launch {
            try {
                checkMessage = checkSosPhoneLocation(context).message
            } finally {
                checking = false
            }
        }
    }) { Text("测试手机定位") }
    if (checking) Text("正在获取手机位置，最多等 ${SOS_LOCATION_TIMEOUT_MS / 1_000L} 秒。")
    checkMessage?.let { Text(it) }
    Text("定位测试不会发送短信。", style = MaterialTheme.typography.bodySmall)
}
