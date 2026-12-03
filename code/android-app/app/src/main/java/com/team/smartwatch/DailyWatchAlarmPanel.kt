package com.team.smartwatch

import android.app.TimePickerDialog
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun DailyWatchAlarmPanel(watch: D3Watch?) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("watch-alarm-draft", Context.MODE_PRIVATE) }
    var saved by remember(prefs) {
        mutableStateOf(DailyWatchAlarm(prefs.getBoolean("enabled", false),
            prefs.getInt("hour", 7).coerceIn(0, 23), prefs.getInt("minute", 0).coerceIn(0, 59)))
    }
    var draft by remember(prefs) { mutableStateOf(saved) }
    var choosing by remember { mutableStateOf(false) }
    if (choosing) {
        DisposableEffect(context) {
            val dialog = TimePickerDialog(context, { _, hour, minute ->
                draft = draft.copy(hour = hour, minute = minute)
            }, draft.hour, draft.minute, true)
            dialog.setOnDismissListener { choosing = false }
            dialog.show()
            onDispose { dialog.setOnDismissListener(null); dialog.dismiss() }
        }
    }
    Text("每日定点闹钟", style = MaterialTheme.typography.titleMedium)
    Text("本机草稿 · ${draft.timeLabel} · ${if (draft.enabled) "开" else "关"}")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Switch(checked = draft.enabled, onCheckedChange = { draft = draft.copy(enabled = it) })
        OutlinedButton(onClick = { choosing = true }) { Text("选择时间") }
    }
    OutlinedButton(enabled = draft != saved, onClick = {
        prefs.edit().putBoolean("enabled", draft.enabled).putInt("hour", draft.hour).putInt("minute", draft.minute).apply()
        saved = draft
    }) { Text("保存闹钟草稿") }
    if (watch?.canReadDailyAlarm == true) {
        watch.dailyAlarm?.let { Text("手表读回 · ${it.timeLabel} · ${if (it.enabled) "开" else "关"}") }
        watch.dailyAlarmMessage?.let { Text(it) }
        OutlinedButton(enabled = watch.canInteract, onClick = watch::loadDailyAlarm) { Text("读取手表闹钟") }
        OutlinedButton(enabled = watch.canInteract && watch.dailyAlarm != draft, onClick = {
            watch.saveDailyAlarm(draft)
        }) { Text("写入手表闹钟") }
    } else {
        Text("写入手表需固件提供每日闹钟接口")
    }
}
