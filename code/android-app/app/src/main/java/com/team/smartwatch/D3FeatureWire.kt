package com.team.smartwatch

private const val UINT32_MAX = 0xffff_ffffL

internal data class D3SettingRange(val min: Int, val max: Int, val step: Int) {
    init {
        require(min > 0 && max >= min && step > 0 && (max - min) % step == 0) { "设置范围无效" }
    }

    operator fun contains(value: Int) = value in min..max && (value - min) % step == 0
}

internal data class D3ReminderValues(val delaySeconds: Int, val activityMinutes: Int, val activityEnabled: Boolean)

internal data class D3ReminderSettings(
    val values: D3ReminderValues,
    val generation: Long,
    val persistedFlags: Int,
    val delay: D3SettingRange,
    val activity: D3SettingRange,
) {
    fun writePayload(values: D3ReminderValues): ByteArray {
        require(values.delaySeconds in delay && values.activityMinutes in activity) { "设置超出手表允许范围" }
        return ByteArray(12).apply {
            this[0] = 1
            putLittleEndian(2, values.delaySeconds.toLong(), 2)
            putLittleEndian(4, values.activityMinutes.toLong(), 2)
            this[6] = if (values.activityEnabled) 1 else 0
            putLittleEndian(8, generation, 4)
        }
    }
}

internal fun d3ReminderSettings(payload: ByteArray): D3ReminderSettings {
    payload.checkReply()
    require(payload.size == 27) { "提醒设置应答长度不符" }
    fun u16(offset: Int) = payload.littleEndian(offset, 2).toInt()
    val flags = payload[2].toInt()
    require(payload[1].toInt() == 1 && flags in 0..3 && u16(3) == 0 && payload[14].toInt() == 0) {
        "提醒设置格式无效"
    }
    val enabled = payload[13].toInt()
    val delay = D3SettingRange(u16(15), u16(17), u16(19))
    val activity = D3SettingRange(u16(21), u16(23), u16(25))
    val values = D3ReminderValues(u16(9), u16(11), enabled == 1)
    require(enabled in 0..1 && values.delaySeconds in delay && values.activityMinutes in activity) {
        "手表返回的提醒设置超出范围"
    }
    return D3ReminderSettings(values, payload.littleEndian(5, 4), flags, delay, activity)
}

internal data class D3Services(val featureBits: Long, val historyPageLimit: Int) {
    fun supports(command: D3Command) = when (command) {
        D3Command.GET_SETTINGS -> featureBits and 1L != 0L
        D3Command.GET_HISTORY -> featureBits and 2L != 0L
        D3Command.GET_HEALTH -> featureBits and 4L != 0L
        D3Command.GET_SAFETY_EVENTS -> featureBits and 8L != 0L
        D3Command.ACK_SAFETY_EVENT -> featureBits and 16L != 0L
        D3Command.CANCEL_SAFETY_EVENT -> featureBits and 32L != 0L
        D3Command.GET_ALARM, D3Command.SET_ALARM -> featureBits and (1L shl 10) != 0L
        D3Command.SET_WEATHER -> featureBits and (1L shl 9) != 0L
        D3Command.OTA_QUERY -> featureBits and 64L != 0L
        else -> error("未知扩展查询")
    }
}

internal fun d3Services(payload: ByteArray): D3Services {
    payload.checkReply()
    require(payload.size == 33 && payload[1].toInt() == 1 && payload[2].toInt() == 0 &&
        payload.slice(30..32).all { it.toInt() == 0 } && payload.littleEndian(7, 2) in 16L..128L) {
        "手表扩展能力应答无效"
    }
    val bits = payload.littleEndian(9, 4)
    val max = payload[20].toInt() and 0xff
    require(bits and 2L == 0L || max in 1..7) { "历史页大小超出协议范围" }
    return D3Services(bits, max)
}

internal enum class D3HistoryFilter(val wire: Int, val label: String) {
    ALL(0, "全部"), MANUAL(1, "手动事件"), DAILY_PARTIAL(2, "每日部分步数"),
}

internal data class D3HistoryPosition(val oldest: Long = 0, val end: Long = 0, val next: Long = 0)
internal data class D3HistoryRecord(val id: Long, val utcSeconds: Long?, val value: Long, val type: Int)
internal data class D3HistoryPage(val position: D3HistoryPosition, val records: List<D3HistoryRecord>)

internal fun d3HistoryRequest(filter: D3HistoryFilter, position: D3HistoryPosition, limit: Int): ByteArray {
    require(limit in 1..7 && (position == D3HistoryPosition() ||
        position.oldest in 1..position.end && position.next in position.oldest..position.end &&
        position.end < UINT32_MAX)) { "历史游标无效" }
    return ByteArray(16).apply {
        this[0] = 1
        this[1] = filter.wire.toByte()
        this[2] = limit.toByte()
        putLittleEndian(4, position.next, 4)
        putLittleEndian(8, position.end, 4)
        putLittleEndian(12, position.oldest, 4)
    }
}

internal fun d3HistoryPage(
    payload: ByteArray,
    filter: D3HistoryFilter,
    requested: D3HistoryPosition,
    limit: Int,
): D3HistoryPage {
    payload.checkReply()
    require(payload.size >= 17 && payload[1].toInt() == 1 && payload[2].toInt() == filter.wire) {
        "历史页格式无效"
    }
    val count = payload[3].toInt()
    val flags = payload[4].toInt()
    require(count in 0..limit && flags in 0..1 && payload.size == 17 + 15 * count) { "历史页长度无效" }
    val position = D3HistoryPosition(payload.littleEndian(5, 4), payload.littleEndian(9, 4), payload.littleEndian(13, 4))
    val (oldest, end, next) = position
    require((flags == 1) == (next == 0L) &&
        (oldest in 1..end && end < UINT32_MAX || end == 0L && oldest == 0L && count == 0 && next == 0L)) {
        "历史快照范围无效"
    }
    if (requested.next != 0L) require(oldest == requested.oldest && end == requested.end) { "历史快照范围发生变化" }
    val start = if (requested.next == 0L) oldest else requested.next
    var previous = start - 1
    val records = List(count) { index ->
        val offset = 17 + 15 * index
        val id = payload.littleEndian(offset, 4)
        val utc = payload.littleEndian(offset + 4, 4)
        val value = payload.littleEndian(offset + 8, 4)
        val type = payload.littleEndian(offset + 12, 2).toInt()
        val valid = payload[offset + 14].toInt()
        require(id in start..end && id > previous && (filter == D3HistoryFilter.ALL || type == filter.wire)) {
            "历史记录顺序或类型无效"
        }
        require(valid == 0 && utc == 0L || valid == 1 && utc in D3_MIN_UTC..D3_MAX_UTC) { "历史时间有效性不符" }
        require(type != 2 || valid == 1 && (utc == D3_MIN_UTC || (utc + 28_800L) % 86_400L == 0L)) {
            "每日部分步数的日期无效"
        }
        previous = id
        D3HistoryRecord(id, utc.takeIf { valid == 1 }, value, type)
    }
    require(next == 0L || next in start..end && next > start && next > previous) { "历史游标未前进" }
    return D3HistoryPage(position, records)
}
