package com.team.smartwatch

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LiveHomeScreen(
    darkTheme: Boolean,
    onToggleTheme: () -> Unit,
    deviceReady: Boolean,
    onConnection: () -> Unit,
    onFavorites: () -> Unit,
    onReminders: () -> Unit,
    weather: @Composable () -> Unit,
    onEmergencyContacts: (() -> Unit)?,
    onDemo: (() -> Unit)?,
    modifier: Modifier = Modifier,
    liveWatchStatus: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier.fillMaxSize(), color = colors.background, contentColor = colors.onBackground) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("智能手表", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = onToggleTheme) {
                    Text(if (darkTheme) "切换白色主题" else "切换黑色主题")
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(onClick = onConnection) {
                    Text(if (deviceReady) "设备详情" else "设备连接")
                }
                OutlinedButton(onClick = onFavorites) { Text("蓝牙收藏") }
                OutlinedButton(onClick = onReminders) { Text("提醒设置") }
                if (onEmergencyContacts != null) {
                    OutlinedButton(onClick = onEmergencyContacts) { Text("紧急联系人") }
                }
            }
            weather()
            liveWatchStatus()
            if (onDemo != null) OutlinedButton(onClick = onDemo) { Text("进入功能演示") }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeWeatherCard(model: PhoneWeatherViewModel, now: Long, lifecycle: Lifecycle, openDetails: () -> Unit) {
    val refresh = rememberWeatherRefresh(model)
    LaunchedEffect(model, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                model.refreshForHome()
                delay(15 * 60 * 1_000L)
            }
        }
    }
    val forecast = model.forecast
    val today = forecast?.takeIf { it.date == forecastDate(now, it.zone) }
    val current = today?.current?.takeIf { it.isFresh(now) }
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHighest),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("天气", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            model.area?.let { Text(it.label, color = colors.onSurfaceVariant) }
            if (current != null) {
                Text("${current.temperature} °C", color = colors.tertiary, style = MaterialTheme.typography.headlineMedium)
                Text("${weatherLabel(current.weatherCode)} · 湿度 ${current.humidityPercent}%")
            } else {
                Text(when {
                    model.loading -> "正在获取天气…"
                    today?.current != null || forecast != null && today == null -> "天气数据已过期，请刷新"
                    today != null -> "当前温湿度暂不可用"
                    else -> "定位后显示所在城市的天气"
                })
            }
            if (today != null) Text("今日 ${weatherLabel(today.weatherCode)} · ${today.low}–${today.high} °C",
                color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            if (!model.loading) model.message?.let { Text(it, color = colors.onSurfaceVariant) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = refresh, enabled = !model.loading) { Text("定位并刷新") }
                TextButton(onClick = openDetails) { Text("手机天气") }
            }
        }
    }
}
