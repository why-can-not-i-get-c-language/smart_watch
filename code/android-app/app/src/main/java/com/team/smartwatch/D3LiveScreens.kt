package com.team.smartwatch

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
internal fun D3HealthScreen(
    watch: D3Watch?, lifecycle: Lifecycle, onBack: () -> Unit, modifier: Modifier,
    onConnect: (() -> Unit)? = null,
) {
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
    val current = watch?.health?.takeIf { resumedAt != null && it.requestedAt >= checkNotNull(resumedAt) }
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack) { Text("返回") }
        Text("手表健康详情", style = MaterialTheme.typography.headlineMedium)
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

private enum class SafetyAction(val label: String) { CANCEL("取消手表 SOS"), DIAL("打开拨号"), MESSAGE("撰写短信") }
private data class SafetyConfirmation(val epoch: Long, val event: D3SafetyEvent, val action: SafetyAction, val contact: SosContact? = null)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun D3SafetyScreen(
    watch: D3Watch?, lifecycle: Lifecycle, contacts: List<SosContact>, onContacts: (() -> Unit)?,
    onBack: () -> Unit, modifier: Modifier, onConnect: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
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
        Text("手机在前台时查询。手表显示「手机已接收」表示事件已记录。")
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
            if (event.phase == 2) {
                availableContacts.forEach { contact ->
                    Text("${contact.name} · ${contact.maskedPhone}")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(SafetyAction.DIAL, SafetyAction.MESSAGE).forEach { action ->
                            OutlinedButton(enabled = ready, onClick = {
                                confirmation = SafetyConfirmation(queue.epoch, event, action, contact)
                            }) { Text(action.label) }
                        }
                    }
                }
            }
        }
        handoff?.let { Text(it) }
    }
    if (selected != null) {
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(selected.action.label) },
            text = { Text(selected.contact?.let { "${it.name} · ${it.maskedPhone}。请在系统页面完成操作。" }
                ?: "将在手表上结束本次 SOS。") },
            confirmButton = {
                TextButton(enabled = ready, onClick = {
                    confirmation = null
                    handoff = null
                    if (selected.action == SafetyAction.CANCEL) watch?.cancelSafety(selected.epoch, selected.event)
                    else watch?.confirmSafetyAction(selected.epoch, selected.event) {
                        if (scope.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            val contact = checkNotNull(selected.contact)
                            val sms = selected.action == SafetyAction.MESSAGE
                            val intent = Intent(if (sms) Intent.ACTION_SENDTO else Intent.ACTION_DIAL,
                                Uri.fromParts(if (sms) "smsto" else "tel", contact.phone, null))
                            if (sms) intent.putExtra("sms_body", "我的手表发出了 SOS，请尽快联系我。")
                            handoff = try {
                                context.startActivity(intent)
                                if (sms) "已打开短信编辑器，请核实发送结果。" else "已打开拨号页面，请核实通话结果。"
                            } catch (_: ActivityNotFoundException) {
                                "手机没有可用的系统应用"
                            } catch (_: SecurityException) {
                                "系统拒绝打开该页面"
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
internal fun D3OtaScreen(watch: D3Watch?, onBack: () -> Unit, modifier: Modifier) {
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack) { Text("返回设备详情") }
        Text("手表升级", style = MaterialTheme.typography.headlineMedium)
        Text(if (watch?.identity == null) "请先连接手表" else watch.otaMessage)
        watch?.ota?.let { state ->
            val why = listOf("无", "手表缺少升级引导程序", "手表分区不匹配", "存储未就绪", "电量条件不满足", "已有任务在运行")
            if (state.reason != 0) Text("原因 · ${why[state.reason]}")
            if (state.capabilities != 0L) Text("当前手机版本提供升级能力查询。")
        }
        OutlinedButton(enabled = watch?.identity != null && watch.canInteract, onClick = { watch?.queryOtaAvailability() }) {
            Text("查询升级能力")
        }
    }
}
