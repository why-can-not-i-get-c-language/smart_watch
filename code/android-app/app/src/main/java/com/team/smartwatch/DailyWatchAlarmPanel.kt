package com.team.smartwatch

import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun DailyWatchAlarmPanel(watch: D3Watch?) {
    val context = LocalContext.current
    val supported = watch?.canReadDailyAlarm == true
    val current = watch?.dailyAlarm
    var draft by remember(watch, current) { mutableStateOf(current?.value) }
    var choosing by remember(watch) { mutableStateOf(false) }
    LaunchedEffect(watch, supported) {
        if (supported && watch != null && watch.awaitFeatureReady()) watch.loadDailyAlarm()
    }
    Text("星期闹钟", style = MaterialTheme.typography.titleMedium)
    if (!supported || watch == null) {
        Text("等待手表支持星期闹钟")
        return
    }
    Text("北京时间 · 按所选星期重复")
    watch.dailyAlarmMessage?.let { Text(it) }
    current?.let {
        val days = listOf("一", "二", "三", "四", "五", "六", "日")
            .filterIndexed { i, _ -> it.value.days and (1 shl i) != 0 }.joinToString("、")
        Text("手表读回 · ${it.value.timeLabel} · ${if (it.value.enabled) "开" else "关"} · ${days.ifEmpty { "未选星期" }}")
    }
    val value = draft
    if (choosing && value != null) {
        DisposableEffect(context, value.hour, value.minute) {
            val dialog = TimePickerDialog(context, { _, hour, minute ->
                draft = draft?.copy(hour = hour, minute = minute)
                choosing = false
            }, value.hour, value.minute, true)
            dialog.setOnDismissListener { choosing = false }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
    OutlinedButton(enabled = watch.canInteract, onClick = watch::loadDailyAlarm) { Text("读取手表闹钟") }
    if (value != null && current != null) {
        val editable = watch.canInteract && !watch.alarmPending
        Switch(checked = value.enabled, enabled = editable && (value.days != 0 || value.enabled),
            onCheckedChange = { draft = value.copy(enabled = it) })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日").forEachIndexed { i, name ->
                val bit = 1 shl i
                FilterChip(selected = value.days and bit != 0, enabled = editable,
                    onClick = {
                        val days = value.days xor bit
                        draft = value.copy(days = days, enabled = value.enabled && days != 0)
                    }, label = { Text(name) })
            }
        }
        if (value.days == 0) Text("至少选择一天才能开启")
        OutlinedButton(enabled = editable, onClick = { choosing = true }) { Text("选择时间 · ${value.timeLabel}") }
        OutlinedButton(enabled = editable && (value != current.value || !current.persisted), onClick = {
            watch.saveDailyAlarm(value, current)
        }) { Text("保存闹钟到手表") }
    }
}
