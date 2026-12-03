package com.team.smartwatch

internal data class DailyWatchAlarm(val enabled: Boolean, val hour: Int, val minute: Int) {
    init { require(hour in 0..23 && minute in 0..59) }
    val timeLabel get() = "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
}

/** Bound to one D3 session once the firmware command and capability contract is confirmed. */
internal interface WatchOptionalPorts {
    fun supportsDailyAlarm(services: D3Services): Boolean
    fun supportsWeather(services: D3Services): Boolean
    suspend fun readDailyAlarm(): DailyWatchAlarm
    suspend fun writeDailyAlarm(value: DailyWatchAlarm)
    suspend fun sendWeather(payload: ByteArray)
}

internal suspend fun WatchOptionalPorts.writeVerifiedAlarm(value: DailyWatchAlarm): DailyWatchAlarm {
    writeDailyAlarm(value)
    return readDailyAlarm().also { check(it == value) { "手表闹钟回读不一致" } }
}
