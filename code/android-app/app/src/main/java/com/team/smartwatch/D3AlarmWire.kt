package com.team.smartwatch

internal data class DailyWatchAlarm(val enabled: Boolean, val hour: Int, val minute: Int, val days: Int) {
    init { require(hour in 0..23 && minute in 0..59 && days in 0..127 && (!enabled || days != 0)) }
    val timeLabel get() = "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"
}

internal data class D3AlarmReadback(val value: DailyWatchAlarm, val persisted: Boolean, val generation: Long)

internal fun d3Alarm(payload: ByteArray): D3AlarmReadback {
    payload.checkReply()
    require(payload.size == 11 && payload.u8(1) == 1 && payload.u8(2) in 0..1 && payload.u8(3) in 0..1) {
        "闹钟回读格式异常"
    }
    return D3AlarmReadback(DailyWatchAlarm(payload.u8(3) == 1, payload.u8(5), payload.u8(6),
        payload.u8(4)), payload.u8(2) == 1, payload.u32(7))
}

internal fun DailyWatchAlarm.writePayload(expectedGeneration: Long): ByteArray = ByteArray(9).apply {
    this[0] = 1
    this[1] = if (enabled) 1 else 0
    this[2] = days.toByte()
    this[3] = hour.toByte()
    this[4] = minute.toByte()
    putLittleEndian(5, expectedGeneration, 4)
}
