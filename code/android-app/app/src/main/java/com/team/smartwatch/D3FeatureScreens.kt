package com.team.smartwatch

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.io.Writer
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class D3DetailPage { SETTINGS, HISTORY, HEALTH, OTA }

@Composable
internal fun D3ReminderScreen(
    watch: D3Watch?,
    linking: Boolean,
    onReconnect: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
    fromHome: Boolean = false,
) {
    var draft by remember(watch) { mutableStateOf<D3ReminderValues?>(null) }
    LaunchedEffect(watch) {
        if (watch != null && watch.awaitFeatureReady()) watch.loadReminderSettings()
    }
    val alarmSupported = watch?.canReadDailyAlarm == true
    LaunchedEffect(watch, alarmSupported) {
        if (alarmSupported && watch != null && watch.awaitFeatureReady()) watch.loadDailyAlarm()
    }
    val settings = watch?.reminderSettings
    val shown = draft ?: settings?.values
    val available = linking && watch?.canInteract == true && watch.settingsSupported != false
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = onBack) { Text(if (fromHome) "返回首页" else "返回设备详情") }
        Text("提醒设置", style = MaterialTheme.typography.headlineSmall)
        if (!linking) {
            Text("手表已断开")
            OutlinedButton(onClick = onReconnect) { Text(if (fromHome) "连接手表" else "重新连接") }
        }
        Text("低活动提醒", style = MaterialTheme.typography.titleMedium)
        Text("达到设定时长仍未检测到新步数时，手表振动提醒。")
        Text(watch?.settingsMessage ?: "等待手表连接")
        OutlinedButton(enabled = available, onClick = {
            draft = null
            watch?.loadReminderSettings()
        }) { Text("读取手表设置") }
        if (settings != null && shown != null && watch?.settingsSupported != false) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = shown.activityEnabled, enabled = available, onCheckedChange = {
                    draft = shown.copy(activityEnabled = it)
                })
                Text(if (shown.activityEnabled) "已开启" else "已关闭")
            }
            StepSetting(shown.activityMinutes, settings.activity, "分钟", available) { draft = shown.copy(activityMinutes = it) }
            Text("一次性提醒延时", style = MaterialTheme.typography.titleMedium)
            StepSetting(shown.delaySeconds, settings.delay, "秒", available) { draft = shown.copy(delaySeconds = it) }
            Text("保存延时后，可以在手表上启动一次提醒。")
            val current = settings.values
            val enabled = if (current.activityEnabled) "开" else "关"
            Text("手表读回：${current.delaySeconds} 秒 · 低活动 ${current.activityMinutes} 分钟 · $enabled")
            if (settings.persistedFlags != 3) Text("手表仍有设置未持久化")
            Button(
                enabled = available && watch?.settingsConfirmationRequired == false && (shown != current || settings.persistedFlags != 3) &&
                    shown.delaySeconds in settings.delay && shown.activityMinutes in settings.activity,
                onClick = { watch?.saveReminderSettings(shown) },
            ) { Text("保存到手表") }
        }
        val oldAlarm = watch?.dailyAlarm
        if (watch != null && oldAlarm?.value?.enabled == true) {
            Text("手表上还有一条旧闹钟 · ${oldAlarm.value.timeLabel}")
            if (watch.alarmPending) {
                OutlinedButton(enabled = watch.canInteract, onClick = watch::loadDailyAlarm) {
                    Text("核对旧闹钟状态")
                }
            } else {
                OutlinedButton(enabled = alarmSupported && watch.canInteract, onClick = {
                    watch.saveDailyAlarm(oldAlarm.value.copy(enabled = false), oldAlarm)
                }) { Text("关闭手表旧闹钟") }
            }
            watch.dailyAlarmMessage?.let { Text(it) }
        }
    }
}

@Composable
private fun StepSetting(value: Int, range: D3SettingRange, unit: String, enabled: Boolean, onChange: (Int) -> Unit) {
    Text("$value $unit（${range.min}–${range.max}，步长 ${range.step}）")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { onChange(value - range.step) }, enabled = enabled && value - range.step in range) {
            Text("减少 ${range.step} $unit")
        }
        OutlinedButton(onClick = { onChange(value + range.step) }, enabled = enabled && value + range.step in range) {
            Text("增加 ${range.step} $unit")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun D3HistoryScreen(
    watch: D3Watch?, store: D3FeatureStore, linking: Boolean,
    onReconnect: () -> Unit, onBack: () -> Unit, modifier: Modifier,
) {
    var filter by rememberSaveable { mutableStateOf(store.history?.filter ?: D3HistoryFilter.ALL) }
    val loaded = store.history?.takeIf { it.filter == filter && it.device.uid == watch?.identity?.uid }
    val complete = loaded?.complete == true
    val records = loaded?.records
    val daily = remember(loaded, complete) {
        if (complete && filter == D3HistoryFilter.DAILY_PARTIAL) {
            records.orEmpty().asReversed().distinctBy { beijingDay(checkNotNull(it.utcSeconds)) }
        } else null
    }
    var exportRequest by remember { mutableStateOf<D3HistoryRead?>(null) }
    var exportMessage by remember { mutableStateOf<String?>(null) }
    val resolver = LocalContext.current.contentResolver
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val request = exportRequest
        if (uri == null || request == null) {
            exportRequest = null
            return@rememberLauncherForActivityResult
        }
        val data = request.records.toList()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val output = resolver.openOutputStream(uri, "wt") ?: throw IOException()
                    output.bufferedWriter(Charsets.UTF_8).use { exportD3HistoryCsv(request.device, data, it) }
                }
                exportMessage = "历史 CSV 已保存"
            } catch (_: IOException) {
                exportMessage = "历史 CSV 保存失败"
            } catch (_: SecurityException) {
                exportMessage = "无法写入所选位置"
            } finally {
                exportRequest = null
            }
        }
    }
    LaunchedEffect(watch, filter) {
        if (watch != null && watch.awaitFeatureReady()) watch.readHistory(filter)
    }
    val available = linking && watch?.canInteract == true && watch.historySupported != false
    val isReading = watch?.historyLoading == true
    LazyColumn(modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            OutlinedButton(onClick = onBack, enabled = exportRequest == null) { Text("返回设备详情") }
            Text("历史记录", style = MaterialTheme.typography.headlineSmall)
            if (!linking) {
                Text("手表已断开。重新连接同一块表可续读。")
                OutlinedButton(onClick = onReconnect) { Text("重新连接") }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                D3HistoryFilter.entries.forEach { option ->
                    FilterChip(selected = filter == option, enabled = !isReading && exportRequest == null,
                        onClick = { filter = option; exportMessage = null }, label = { Text(option.label) })
                }
            }
            Text(when {
                watch?.historySupported == false -> "当前手表固件不支持历史查询"
                isReading -> "正在读取 · ${records?.size ?: 0} 条"
                else -> loaded?.message ?: "等待手表历史"
            })
            if (filter == D3HistoryFilter.DAILY_PARTIAL) Text("北京日界 · 每日部分汇总（PARTIAL）")
            if (complete && records.isNullOrEmpty()) Text("此筛选下没有记录")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isReading) {
                    OutlinedButton(onClick = { watch?.pauseHistory() }) { Text("暂停读取") }
                } else {
                    val restart = loaded?.let { it.complete || it.expired } == true
                    OutlinedButton(enabled = available && exportRequest == null, onClick = {
                        exportMessage = null
                        watch?.readHistory(filter, restart = restart)
                    }) { Text(if (restart) "重新读取" else "继续读取") }
                }
                if (complete) {
                    OutlinedButton(enabled = exportRequest == null, onClick = {
                        exportRequest = loaded
                        exportMessage = null
                        try {
                            picker.launch("smartwatch-history-${loaded.filter.name.lowercase(Locale.ROOT)}.csv")
                        } catch (_: ActivityNotFoundException) {
                            exportRequest = null
                            exportMessage = "没有可用的文件保存应用"
                        }
                    }) { Text("导出完整历史 CSV") }
                }
            }
            exportMessage?.let { Text(it) }
        }
        items(daily ?: records.orEmpty(), key = { it.id }) { record ->
            val time = record.utcSeconds?.let(::formatD3Time) ?: "时间未知"
            Text("#${record.id} · $time · ${record.description()}")
        }
    }
}

internal suspend fun D3Watch.awaitFeatureReady(): Boolean =
    withTimeoutOrNull(20_000L) { snapshotFlow { identity != null && canInteract }.first { it } } ?: false

private fun D3HistoryRecord.description() = when (type) {
    1 -> "手动事件 #$value"
    2 -> "部分汇总 $value 步"
    0x0100 -> "系统记录 $value"
    else -> "类型 $type · $value"
}

internal fun exportD3HistoryCsv(device: D3Identity, records: Iterable<D3HistoryRecord>, output: Writer) {
    output.write("device_uid,firmware_version,record_id,type,utc_seconds,time_validity,value,unit,scope\r\n")
    records.forEach { record ->
        val unit = when (record.type) {
            1 -> "event_number"
            2 -> "steps"
            0x0100 -> "system"
            else -> ""
        }
        val values = listOf(device.uid, device.firmware, record.id, record.type, record.utcSeconds ?: "",
            if (record.utcSeconds == null) "missing" else "valid", record.value, unit,
            if (record.type == 2) "PARTIAL" else "")
        output.write(values.joinToString(",") { "\"${it.toString().replace("\"", "\"\"")}\"" } + "\r\n")
    }
}
