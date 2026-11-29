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
