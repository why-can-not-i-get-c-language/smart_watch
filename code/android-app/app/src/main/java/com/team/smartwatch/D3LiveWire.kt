package com.team.smartwatch

private const val NO_AGE = 0xffff_ffffL

internal fun ByteArray.u8(index: Int) = this[index].toInt() and 255
internal fun ByteArray.u32(index: Int) = littleEndian(index, 4)

internal data class D3Health(
    val heart: D3Reading, val oxygen: D3Reading, val quality: Int, val measurement: Int,
    val flags: Int, val rawAgeMs: Long?, val requestedAt: Long, val receivedAt: Long, val transportMs: Long,
) {
    fun ageAt(age: Long?, elapsed: Long): Long? = age?.plus(transportMs + (elapsed - receivedAt).coerceAtLeast(0))

    fun readingAt(reading: D3Reading, elapsed: Long): D3Reading =
        if (reading.state == D3DataState.VALID && (ageAt(reading.ageMs, elapsed) ?: Long.MAX_VALUE) >= 1_000L)
            reading.copy(state = D3DataState.STALE, value = null) else reading
}

internal fun d3Health(reply: D3Reply): D3Health {
    val p = reply.payload
    p.checkReply()
    require(p.size == 33 && p.u8(1) == 1 && p.u8(4) <= 11 && p.u8(5) <= 4 &&
        p.u8(6) in 0..7 && p.littleEndian(11, 2) == 0L) { "健康详情应答格式无效" }
    val oxygenEstimated = p.u8(6) and 1 != 0
    val raw = p.u32(13).takeUnless { it == NO_AGE }
    require(p.u8(6) and 4 == 0 || raw != null && raw < 200L) { "原始样本有效位与时效不符" }
    fun reading(stateAt: Int, valueAt: Int, ageAt: Int, limit: Long): D3Reading {
        val state = D3DataState.entries.getOrNull(p.u8(stateAt)) ?: error("未知健康有效位")
        val value = p.littleEndian(valueAt, 2)
        val age = p.u32(ageAt).takeUnless { it == NO_AGE }
        require(if (state == D3DataState.VALID)
            age != null && age < 1_000L && value in 1..limit && p.u8(4) == 6 && p.u8(6) and 6 == 6
        else value == 0L) { "健康数值与有效位不符" }
        return D3Reading(state, value.takeIf { state == D3DataState.VALID }, age)
    }
    val heart = reading(2, 7, 17, 65535L)
    val oxygen = reading(3, 9, 21, 10_000L)
    require(oxygen.state != D3DataState.VALID || oxygenEstimated) { "缺少血氧估算标记" }
    return D3Health(heart, oxygen, p.u8(4), p.u8(5), p.u8(6), raw,
        reply.sent.elapsedMs, reply.received.elapsedMs, reply.elapsedMs.coerceAtLeast(0L))
}

internal data class D3SafetyEvent(
    val id: Long, val revision: Long, val utc: Long?, val updatedMs: Long,
    val source: Int, val phase: Int, val flags: Int,
) {
    val acknowledged get() = flags and 2 != 0
    val active get() = flags and 4 != 0
}

internal data class D3SafetyPage(val epoch: Long, val next: Long, val events: List<D3SafetyEvent>)

internal fun d3SafetyQuery(epoch: Long, cursor: Long) = ByteArray(12).apply {
    this[0] = 1
    this[1] = 3
    putLittleEndian(4, epoch, 4)
    putLittleEndian(8, cursor, 4)
}

internal fun d3SafetyPage(p: ByteArray, epoch: Long, cursor: Long): D3SafetyPage {
    p.checkReply()
    require(p.size >= 29 && p.u8(1) == 1 && p.u8(2) in 0..3 && p.u8(3) in 0..1 && p.u8(4) == 0 &&
        p.size == 29 + p.u8(2) * 24) { "SOS 队列格式无效" }
    val receivedEpoch = p.u32(5)
    val oldest = p.u32(9)
    val newest = p.u32(13)
    val next = p.u32(17)
    val count = p.u8(2)
    require(receivedEpoch > 0 && (epoch == 0L || receivedEpoch == epoch) &&
        (p.u8(3) == 1) == (next == 0L) &&
        if (count == 0) oldest == 0L && newest == 0L && next == 0L && cursor == 0L
        else oldest in 1..newest) { "SOS 队列范围无效" }
    var previous = maxOf(oldest, cursor) - 1
    val events = List(count) { i ->
        val o = 29 + i * 24
        val id = p.u32(o)
        val revision = p.u32(o + 4)
        val utc = p.u32(o + 8)
        val phase = p.u8(o + 21)
        val flags = p.u8(o + 22)
        val source = p.u8(o + 20)
        require(id in oldest..newest && id > previous && revision != 0L && source in 1..2 &&
            phase in 1..3 && flags in 0..15 && p.u8(o + 23) == 0 &&
            (flags and 4 != 0) == (phase != 3) &&
            (flags and 8 == 0 || phase == 2 && flags and 2 == 0) &&
            (if (flags and 1 == 0) utc == 0L else utc in D3_MIN_UTC..D3_MAX_UTC)) { "SOS 事件格式无效" }
        previous = id
        D3SafetyEvent(id, revision, utc.takeIf { it != 0L }, p.u32(o + 16), source, phase, flags)
    }
    require(next == 0L || next > previous && next <= newest) { "SOS 游标未前进" }
    return D3SafetyPage(receivedEpoch, next, events)
}

internal fun d3SafetyMutation(epoch: Long, event: D3SafetyEvent, cancel: Boolean) = ByteArray(16).apply {
    this[0] = 1
    this[1] = if (cancel) 1 else 0
    putLittleEndian(4, epoch, 4)
    putLittleEndian(8, event.id, 4)
    putLittleEndian(12, event.revision, 4)
}

internal fun d3SafetyMutationResult(p: ByteArray, epoch: Long, event: D3SafetyEvent, cancel: Boolean): D3SafetyEvent {
    p.checkReply()
    require(p.size == 21 && p.u8(1) == 1 && p.u8(4) == 0 && p.u32(5) == epoch && p.u32(9) == event.id) {
        "SOS 操作应答不匹配"
    }
    val revision = p.u32(13)
    val phase = p.u8(2)
    val flags = p.u8(3)
    require(flags in 0..15 && flags and 1 == event.flags and 1 &&
        if (cancel) phase == 3 && flags and 12 == 0 && revision == event.revision + 1
        else phase == event.phase && flags and 10 == 2 && flags and 4 == event.flags and 4 &&
            revision == event.revision) { "SOS 操作应答的修订或状态无效" }
    return event.copy(revision = revision, phase = phase, flags = flags, updatedMs = p.u32(17))
}

internal data class D3OtaAvailability(
    val state: Int, val reason: Int, val capabilities: Long, val hardware: Int = 0, val revision: Int = 0,
    val target: Long = 0, val maxImage: Long = 0, val maxChunk: Int = 0, val headerBytes: Int = 0,
    val confirmed: Int = 0, val lastError: Long = 0, val manifest: D3OtaHeader? = null,
    val activeBase: Long = 0,
) {
    fun has(bit: Long) = capabilities and bit != 0L

    val statusLabel: String get() = listOf("禁用", "空闲", "准备中", "接收中", "校验中",
        "已校验", "等待安装", "正在安装", "安装成功", "失败")[state]
    val reasonLabel: String get() = listOf("无", "手表缺少升级引导程序", "手表分区不匹配",
        "存储未就绪", "电量条件不满足", "有活动任务")[reason]
}

internal fun d3OtaAvailability(p: ByteArray): D3OtaAvailability {
    p.checkReply()
    require(p.size == 109 && p.u8(1) == 1 && p.u8(2) in 0..9 && p.u8(3) in 0..5 && p.u8(4) == 0 &&
        p.u32(5) in 0L..63L && p.littleEndian(35, 2) == 0L && p.littleEndian(107, 2) == 0L) {
        "升级查询格式无效"
    }
    val manifest = p.littleEndian(33, 2)
    require(manifest == 64L || manifest == 0L && p.slice(37..100).all { it.toInt() == 0 }) { "升级镜像状态无效" }
    val header = if (manifest == 64L) decodeOtaHeader(p.copyOfRange(37, 101)) else null
    val offset = p.u32(25)
    require(offset <= (header?.size?.toLong() ?: 0L) && offset % 4 == 0L) { "升级确认偏移无效" }
    return D3OtaAvailability(p.u8(2), p.u8(3), p.u32(5), p.littleEndian(9, 2).toInt(),
        p.littleEndian(11, 2).toInt(), p.u32(13), p.u32(17), p.littleEndian(21, 2).toInt(),
        p.littleEndian(23, 2).toInt(), offset.toInt(), p.u32(29), header, p.u32(101))
}
