package com.team.smartwatch

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel

// The activity retains the cursor and uncertain saves when a new BLE connection is created.
internal class D3FeatureStore : ViewModel() {
    var history by mutableStateOf<D3HistoryRead?>(null)
    var otaFile by mutableStateOf<D3OtaSelection?>(null)
    var otaInstall by mutableStateOf<D3OtaInstall?>(null)
    var otaCheckpoint by mutableStateOf<D3OtaCheckpoint?>(null)
    val unconfirmedAlarms = mutableStateMapOf<String, DailyWatchAlarm>()
    val unconfirmedSettings = mutableStateMapOf<String, D3ReminderValues>()
}

internal class D3HistoryRead(val device: D3Identity, val filter: D3HistoryFilter) {
    val records = mutableStateListOf<D3HistoryRecord>()
    var position by mutableStateOf(D3HistoryPosition())
        private set
    var complete by mutableStateOf(false)
        private set
    var expired by mutableStateOf(false)
    var message by mutableStateOf("等待历史应答")

    fun accept(page: D3HistoryPage) {
        check(page.records.firstOrNull()?.let { it.id > (records.lastOrNull()?.id ?: 0) } != false) {
            "历史记录重复或倒序"
        }
        records.addAll(page.records)
        position = page.position
        complete = position.next == 0L
        message = if (complete) "历史读取完成" else "已读取 ${records.size} 条"
    }
}


internal data class D3OtaSelection(val uid: String, val image: D3OtaImage, val name: String)
internal data class D3OtaInstall(
    val uid: String, val header: D3OtaHeader, val connection: Any, val reconnectUntil: Long,
)
internal data class D3OtaCheckpoint(
    val uid: String, val epoch: Long?, val uptime: Long, val elapsed: Long, val connection: Any,
) {
    fun sameBoot(snapshot: D3Snapshot, currentEpoch: Long?, currentConnection: Any): Boolean {
        if (epoch != null && currentEpoch != null) return epoch == currentEpoch
        if (connection !== currentConnection) return false
        val deviceDelta = (snapshot.status.uptimeMs - uptime) and 0xffff_ffffL
        val phoneDelta = snapshot.receivedElapsedMs - elapsed
        return phoneDelta >= 0L && kotlin.math.abs(deviceDelta - phoneDelta) <= 1_500L
    }
}
