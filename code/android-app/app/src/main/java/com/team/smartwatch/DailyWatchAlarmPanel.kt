package com.team.smartwatch

import android.app.TimePickerDialog
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private val weekdays = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
private const val ALL_DAYS = 127
private const val LIST_KEY = "alarms"

private val DailyWatchAlarm.presetKey get() = (hour * 60 + minute) * 128 + days

private fun alarmPreset(key: Int): DailyWatchAlarm {
    val minutes = key / 128
    return DailyWatchAlarm(false, minutes / 60, minutes % 60, key % 128)
}

private fun alarmDays(days: Int): String = when (days) {
    0 -> "未选星期"
    ALL_DAYS -> "每天"
    31 -> "周一至周五"
    else -> weekdays.filterIndexed { index, _ -> days and (1 shl index) != 0 }.joinToString("、")
}

@Composable
internal fun WatchAlarmListScreen(watch: D3Watch?, onBack: () -> Unit, modifier: Modifier) {
    Column(
        modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(onClick = onBack) { Text("返回首页") }
        DailyWatchAlarmPanel(watch)
    }
}

@Composable
internal fun DailyWatchAlarmPanel(watch: D3Watch?) {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("watch-alarm-presets", Context.MODE_PRIVATE) }
    var saved by remember(preferences) {
        mutableStateOf(preferences.getString(LIST_KEY, "").orEmpty().split(',')
            .mapNotNull(String::toIntOrNull).filter { it in 1 until 24 * 60 * 128 && it % 128 != 0 }.distinct())
    }
    fun updateList(next: List<Int>) {
        preferences.edit().putString(LIST_KEY, next.joinToString(",")).apply()
        saved = next
    }

    var draftKey by rememberSaveable { mutableStateOf<Int?>(null) }
    var editingKey by rememberSaveable { mutableStateOf<Int?>(null) }
    var deletingKey by rememberSaveable { mutableStateOf<Int?>(null) }
    val supported = watch?.canReadDailyAlarm == true
    val current = watch?.dailyAlarm
    val canRead = watch?.identity != null && (supported || !watch.alarmCapabilityKnown)
    val canWrite = supported && watch?.canInteract == true && !watch.alarmPending && current != null
    val currentKey = current?.value?.takeIf { it.days != 0 }?.presetKey
    LaunchedEffect(watch, watch?.identity?.uid) {
        if (canRead && watch != null && watch.awaitFeatureReady()) watch.loadDailyAlarm()
    }

    Text("星期闹钟", style = MaterialTheme.typography.titleMedium)
    Text("北京时间 · 手表同时启用一条")
    if (canRead && watch != null) {
        watch.dailyAlarmMessage?.let { Text(it) }
        OutlinedButton(enabled = watch.canInteract, onClick = watch::loadDailyAlarm) { Text("读取手表闹钟") }
        current?.value?.let { Text("手表读回 · ${it.timeLabel} · ${if (it.enabled) "开" else "关"} · ${alarmDays(it.days)}") }
    } else {
        Text(if (watch?.alarmCapabilityKnown == true) "当前固件未开放星期闹钟" else "连接手表后，可开启已保存的闹钟")
    }

    Text("已保存的闹钟", style = MaterialTheme.typography.titleMedium)
    if (saved.isEmpty()) Text("还没有保存闹钟")
    val visible = (saved + listOfNotNull(currentKey)).distinct().sorted()
    for (key in visible) {
        val preset = alarmPreset(key)
        val active = currentKey == key && current?.value?.enabled == true
        val local = key in saved
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(preset.timeLabel, style = MaterialTheme.typography.headlineMedium)
                        Text(alarmDays(preset.days))
                        if (!local) Text("手表当前配置")
                    }
                    Switch(
                        checked = active,
                        enabled = canWrite,
                        modifier = Modifier.semantics { contentDescription = "${preset.timeLabel} 手表闹钟" },
                        onCheckedChange = { enabled ->
                            if (watch != null && current != null) {
                                watch.saveDailyAlarm(preset.copy(enabled = enabled), current)
                            }
                        },
                    )
                }
                Row {
                    TextButton(enabled = !local || !active, onClick = {
                        editingKey = key.takeIf { local }
                        draftKey = key
                    }) { Text(if (local) "编辑" else "存入列表") }
                    if (local) {
                        TextButton(enabled = !active, onClick = { deletingKey = key }) { Text("删除") }
                    }
                }
            }
        }
    }
    OutlinedButton(onClick = {
        editingKey = null
        draftKey = DailyWatchAlarm(false, 7, 0, ALL_DAYS).presetKey
    }) { Text("＋ 新增闹钟") }

    draftKey?.let { key ->
        AlarmPresetDialog(
            value = alarmPreset(key),
            editing = editingKey != null,
            onChange = { draftKey = it.presetKey },
            onDismiss = { draftKey = null },
            onSave = {
                updateList((saved.filter { it != editingKey } + key).distinct())
                draftKey = null
            },
        )
    }

    deletingKey?.let { key ->
        AlertDialog(
            onDismissRequest = { deletingKey = null },
            title = { Text("删除 ${alarmPreset(key).timeLabel} 闹钟？") },
            confirmButton = {
                TextButton(onClick = {
                    updateList(saved - key)
                    deletingKey = null
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deletingKey = null }) { Text("取消") } },
        )
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun AlarmPresetDialog(
    value: DailyWatchAlarm,
    editing: Boolean,
    onChange: (DailyWatchAlarm) -> Unit,
    onDismiss: () -> Unit,
    onSave: () -> Unit,
) {
    val context = LocalContext.current
    var choosingTime by remember { mutableStateOf(false) }
    if (choosingTime) {
        DisposableEffect(context) {
            val dialog = TimePickerDialog(context, { _, hour, minute ->
                onChange(value.copy(hour = hour, minute = minute))
                choosingTime = false
            }, value.hour, value.minute, true)
            dialog.setOnDismissListener { choosingTime = false }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing) "编辑闹钟" else "新增闹钟") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { choosingTime = true }) { Text("选择时间 · ${value.timeLabel}") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    weekdays.forEachIndexed { index, day ->
                        val bit = 1 shl index
                        FilterChip(selected = value.days and bit != 0,
                            onClick = { onChange(value.copy(days = value.days xor bit)) },
                            label = { Text(day) })
                    }
                }
                if (value.days == 0) Text("请至少选择一天")
            }
        },
        confirmButton = { TextButton(enabled = value.days != 0, onClick = onSave) { Text("保存到列表") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
