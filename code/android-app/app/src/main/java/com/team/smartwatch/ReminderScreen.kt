package com.team.smartwatch

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun ReminderScreen(
    model: ReminderViewModel,
    connection: Connection,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedButton(onClick = onBack) { Text("返回首页") }
        Text("手表提醒", style = MaterialTheme.typography.headlineMedium)
        Text("模拟设置 · 草稿保存在手机", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("一次性延时提醒", style = MaterialTheme.typography.titleMedium)
                Text("延时：${model.delaySeconds} 秒 · 30–300 秒")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val editable = !model.delaySaving && !model.countdownActive
                    OutlinedButton(
                        enabled = editable && model.delaySeconds > reminderDelayOptions.first,
                        onClick = { model.adjustDelay(-30) },
                    ) { Text("减少 30 秒") }
                    OutlinedButton(
                        enabled = editable && model.delaySeconds < reminderDelayOptions.last,
                        onClick = { model.adjustDelay(30) },
                    ) { Text("增加 30 秒") }
                }
                Text(model.delayMessage)
                Text(model.confirmedDelay?.let { "模拟手表回读：$it 秒" } ?: "模拟手表回读：尚未确认")
                Button(
                    enabled = connection == Connection.SYNCED && !model.delaySaving && !model.countdownActive,
                    onClick = model::saveDelay,
                ) { Text("保存延时设置") }
                if (model.countdownActive) {
                    OutlinedButton(onClick = model::cancelCountdown) { Text("取消单次提醒") }
                } else {
                    OutlinedButton(
                        enabled = connection == Connection.SYNCED && !model.delaySaving &&
                            model.confirmedDelay == model.delaySeconds,
                        onClick = model::startCountdown,
                    ) { Text("模拟开始一次提醒") }
                }
            }
        }
        Text("演示结果：${model.reply.label}")
        OutlinedButton(
            enabled = !model.phase.busy && !model.delaySaving,
            onClick = model::nextReply,
        ) { Text("切换演示结果") }
    }
}
