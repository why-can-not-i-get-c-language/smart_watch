package com.team.smartwatch

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
internal fun D3HealthScreen(
    watch: D3Watch?, lifecycle: Lifecycle, onBack: () -> Unit, modifier: Modifier,
    onConnect: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val history = remember(context) { HealthTrendStore(context) }
    var trend by rememberSaveable { mutableStateOf<HealthTrendMetric?>(null) }
    var resumedAt by remember(watch) { mutableStateOf<Long?>(null) }
    var tick by remember(watch) { mutableStateOf(0L) }
    LaunchedEffect(watch, lifecycle) {
        if (watch == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val start = SystemClock.elapsedRealtime()
            resumedAt = start
            try {
                var nextQuery = start
                while (true) {
                    tick = SystemClock.elapsedRealtime()
                    if (tick >= nextQuery && watch.canRefresh) {
                        watch.pollHealth()
                        nextQuery = tick + 500L
                    }
                    delay(100)
                }
            } finally {
                resumedAt = null
            }
        }
    }
    val selectedTrend = trend
    if (selectedTrend != null) {
        BackHandler { trend = null }
        val device = watch?.identity?.uid ?: history.lastDevice()
        val hours = remember(device, tick / 1_000L) { history.read(device, System.currentTimeMillis()) }
        LiveHealthTrendScreen(selectedTrend, hours, { trend = null }, modifier)
        return
    }
    val current = watch?.health?.takeIf { resumedAt != null && it.requestedAt >= checkNotNull(resumedAt) }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack) { Text("返回") }
        Text("手表健康详情", style = MaterialTheme.typography.headlineMedium)
        OutlinedButton(onClick = { trend = HealthTrendMetric.HEART_RATE }) { Text("心率 24 小时记录") }
        OutlinedButton(onClick = { trend = HealthTrendMetric.OXYGEN }) { Text("估算血氧 24 小时记录") }
        if (current == null) {
            if (watch?.identity == null) {
                Text("连接手表后查看心率和估算血氧")
                if (onConnect != null) OutlinedButton(onClick = onConnect) { Text("设备连接") }
            } else {
                Text(watch.healthMessage)
            }
        } else {
            val heartbeat = current.readingAt(current.heart, tick)
            val oxygen = current.readingAt(current.oxygen, tick)
            val sourceAge = current.ageAt(current.rawAgeMs, tick)
            val sampleFresh = current.flags and 4 != 0 && sourceAge != null && sourceAge < 200L
            Text("心率 · ${heartbeat.value?.let(::formatD3HeartRate) ?: heartbeat.state.label}")
            Text("估算血氧 · ${oxygen.value?.let(::formatD3Oxygen) ?: oxygen.state.label}")
            val quality = if (current.flags and 4 != 0 && !sampleFresh) "采样已过期" else healthQuality[current.quality]
            val measurement = if (current.measurement == 3 && heartbeat.value == null && oxygen.value == null)
                "等待新的有效结果" else healthMeasurement[current.measurement]
            Text("信号质量 · $quality")
            Text("测量状态 · $measurement")
            Text("原始采样距今 ${sourceAge?.let { "$it 毫秒" } ?: "未知"}")
            Text("结果距今 · 心率 ${current.ageAt(current.heart.ageMs, tick)?.let { "$it 毫秒" } ?: "未知"} · 血氧 ${current.ageAt(current.oxygen.ageMs, tick)?.let { "$it 毫秒" } ?: "未知"}")
        }
    }
}

private val healthQuality = listOf("无样本", "无接触", "预热", "满量程饱和", "弱信号", "信号不稳定",
    "信号可供分析", "数据错误", "环境光过强", "传感器读取错误", "读取超时", "样本已过期")
private val healthMeasurement = listOf("无信号", "采集中", "分析中", "至少一项结果有效", "本次测量未通过质量检查")

private enum class SafetyAction(val label: String) { CANCEL("取消手表 SOS"), MESSAGE("撰写短信") }
private data class SafetyConfirmation(val epoch: Long, val event: D3SafetyEvent, val action: SafetyAction, val contact: SosContact? = null)

@Composable
internal fun D3SafetyScreen(
    watch: D3Watch?, lifecycle: Lifecycle, contacts: List<SosContact>, onContacts: (() -> Unit)?,
    onBack: () -> Unit, modifier: Modifier, onConnect: () -> Unit, monitorActive: Boolean, openRequest: Int,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    DisposableEffect(watch, openRequest) {
        watch?.setSafetyScreenVisible(true)
        onDispose { watch?.setSafetyScreenVisible(false) }
    }
    val queue = watch?.safetyQueue
    val ready = watch?.safetyCurrent == true && watch.canInteract
    val availableContacts = contacts.withoutDemoContacts().filter { contactError(it.name, it.phone) == null }
    var confirmation by remember(watch) { mutableStateOf<SafetyConfirmation?>(null) }
    var handoff by remember(watch) { mutableStateOf<String?>(null) }
    val selected = confirmation?.takeIf { prompt -> queue?.epoch == prompt.epoch &&
        queue.events.any { it.id == prompt.event.id && it.revision == prompt.event.revision && it.active } }
    LaunchedEffect(selected) { if (selected == null) confirmation = null }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = onBack) { Text("返回") }
        Text("手表 SOS", style = MaterialTheme.typography.headlineMedium)
        if (watch?.identity == null) {
            Text("请先连接手表")
            OutlinedButton(onClick = onConnect) { Text("设备连接") }
        } else {
            Text(watch.safetyMessage)
        }
        Text("打开本页后，已接收的求助会按自动短信设置发送。")
        Text("「手机已接收」表示事件已记录。")
        LiveSosAlertSettings(monitorActive)
        watch?.autoSmsMessage?.let { Text(it) }
        if (queue?.previousUnresolved == true) Text("手表曾重启，上一轮未结束的 SOS 结果未知。")
        if (availableContacts.isEmpty()) {
            Text("请先保存紧急联系人。")
            if (onContacts != null) OutlinedButton(onClick = onContacts) { Text("设置紧急联系人") }
        }
        queue?.events?.asReversed()?.forEach { event ->
            val source = if (event.source == 1) "手动 SOS" else "跌倒事件"
            Text("$source #${event.id} · ${when (event.phase) { 1 -> "倒计时"; 2 -> "已发起"; else -> "已取消" }}",
                style = MaterialTheme.typography.titleMedium)
            Text(event.utc?.let(::formatD3Time) ?: "发起时间未知")
            Text(if (event.acknowledged) "手机已接收" else "等待手表确认接收记录")
            if (event.active) {
                OutlinedButton(enabled = ready, onClick = { confirmation = SafetyConfirmation(queue.epoch, event, SafetyAction.CANCEL) }) {
                    Text("取消此 SOS")
                }
            }
            watch?.identity?.uid?.let { uid ->
                if (event.phase != 1) LiveSosSmsResults("$uid:${queue.epoch}:${event.id}")
            }
            if (event.phase == 2) {
                availableContacts.forEach { contact ->
                    Text("${contact.name} · ${contact.maskedPhone}")
                    OutlinedButton(enabled = ready, onClick = {
                        confirmation = SafetyConfirmation(queue.epoch, event, SafetyAction.MESSAGE, contact)
                    }) { Text(SafetyAction.MESSAGE.label) }
                }
            }
        }
        handoff?.let { Text(it) }
    }
    if (selected != null) {
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(selected.action.label) },
            text = { Text(selected.contact?.let { "${it.name} · ${it.maskedPhone}。如已启用自动发送，请先核对状态，再决定是否手动发送。" }
                ?: "将在手表上结束本次 SOS。") },
            confirmButton = {
                TextButton(enabled = ready, onClick = {
                    confirmation = null
                    handoff = null
                    if (selected.action == SafetyAction.CANCEL) watch?.cancelSafety(selected.epoch, selected.event)
                    else scope.launch {
                        val body = liveSosSmsBody(context)
                        watch?.confirmSafetyAction(selected.epoch, selected.event) {
                            if (scope.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                                val contact = checkNotNull(selected.contact)
                                val intent = Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", contact.phone, null))
                                    .putExtra("sms_body", body)
                                handoff = try {
                                    context.startActivity(intent)
                                    "已打开短信编辑器，请核实发送结果。"
                                } catch (_: ActivityNotFoundException) {
                                    "手机没有可用的短信应用"
                                } catch (_: SecurityException) {
                                    "系统拒绝打开短信应用"
                                }
                            }
                        }
                    }
                }) { Text("确认") }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("返回") } },
        )
    }
}

@Composable
private fun LiveSosSmsResults(eventKey: String) {
    val context = LocalContext.current
    val preferences = remember(context) { sosSmsPreferences(context) }
    val receipts = remember(context) { SosSmsReceipts(context) }
    var refreshed by remember(eventKey) { mutableStateOf(System.currentTimeMillis()) }
    var revision by remember(eventKey) { mutableStateOf(0) }
    DisposableEffect(preferences, eventKey) {
        val change = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "result:$eventKey") revision++
        }
        preferences.registerOnSharedPreferenceChangeListener(change)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(change) }
    }
    val results = remember(eventKey, revision, refreshed) { receipts.results(eventKey, refreshed) }
    val waiting = results.any { it.status == "等待发送结果" }
    LaunchedEffect(waiting, eventKey) {
        if (waiting) while (true) {
            delay(5_000L)
            refreshed = System.currentTimeMillis()
        }
    }
    for (person in results) {
        Text("${person.name} · ${person.number} · ${person.status}")
        if (person.detail.isNotEmpty()) Text(person.detail)
    }
    if (results.isEmpty() && receipts.attempted(eventKey)) Text("旧版短信记录 · 发送结果未知")
}

@Composable
private fun LiveSosAlertSettings(monitorActive: Boolean) {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(SosNotification.isEnabled(context, live = true)) }
    var asked by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        enabled = SosNotification.isEnabled(context, live = true)
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        enabled = SosNotification.isEnabled(context, live = true)
    }
    Text(when {
        !enabled -> "SOS 通知未允许"
        monitorActive -> "锁屏 SOS 监听中"
        else -> "连接手表后可在锁屏时接收 SOS"
    })
    OutlinedButton(onClick = {
        if (Build.VERSION.SDK_INT >= 33 && !asked &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            asked = true
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else settings.launch(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", context.packageName, null)))
    }) { Text(if (enabled) "管理 SOS 通知" else "开启 SOS 通知") }
}
