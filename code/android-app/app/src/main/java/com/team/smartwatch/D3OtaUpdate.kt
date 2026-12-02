package com.team.smartwatch

import java.io.InputStream
import java.util.zip.CRC32
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal const val OTA_HEADER = 64
internal const val OTA_MAX_IMAGE = 0x70000
internal const val OTA_TARGET = 0x08010000L
internal const val OTA_RECEIVE = 1L
internal const val OTA_VERIFY = 2L
internal const val OTA_INSTALL = 4L
internal const val OTA_LINK_RESUME = 8L
internal const val OTA_POWER_RESUME = 16L
internal const val OTA_RECOVERY = 32L

internal data class D3OtaHeader(
    val bytes: ByteArray, val hardware: Int, val revision: Int, val target: Long, val size: Int,
    val crc: Long, val versionCode: Long, val firmware: String, val headerCrc: Long,
)

internal data class D3OtaImage(val header: D3OtaHeader, val image: ByteArray)

internal fun readOtaFile(input: InputStream): D3OtaImage {
    val bytes = ByteArray(OTA_HEADER)
    fun readExact(array: ByteArray) {
        var done = 0
        while (done < array.size) {
            val n = input.read(array, done, array.size - done)
            require(n > 0) { "升级文件长度不足" }
            done += n
        }
    }
    readExact(bytes)
    val header = decodeOtaHeader(bytes)
    val image = ByteArray(header.size)
    readExact(image)
    require(input.read() == -1 && otaCrc(image) == header.crc) { "升级文件长度或镜像 CRC 校验失败" }
    val stack = image.u32(0)
    val reset = image.u32(4)
    require(stack in 0x20000000L..0x20020000L && stack % 8L == 0L &&
        reset and 1L != 0L && (reset and 1L.inv()) in header.target until header.target + header.size) {
        "固件启动向量不匹配"
    }
    return D3OtaImage(header, image)
}

private fun otaCrc(bytes: ByteArray, count: Int = bytes.size): Long =
    CRC32().apply { update(bytes, 0, count) }.value

internal fun decodeOtaHeader(bytes: ByteArray): D3OtaHeader {
    require(bytes.size == OTA_HEADER && bytes.copyOfRange(0, 8).toString(Charsets.US_ASCII) == "SWOTA001") {
        "请选择本项目的 .swota 文件"
    }
    val size = bytes.u32(20)
    val nameLength = bytes.u8(32)
    require(bytes.littleEndian(8, 2) == 1L && bytes.littleEndian(10, 2) == OTA_HEADER.toLong() &&
        bytes.littleEndian(12, 2) == 1L && bytes.littleEndian(14, 2) == 0L && bytes.u32(16) == OTA_TARGET &&
        size in 8L..OTA_MAX_IMAGE.toLong() && size % 4 == 0L && bytes.u32(28) != 0L &&
        nameLength in 1..23 && bytes.slice(33..35).all { it.toInt() == 0 } &&
        bytes.slice(36 until 36 + nameLength).all { it.toInt() in 0x21..0x7E } &&
        bytes.slice(36 + nameLength until 60).all { it.toInt() == 0 } &&
        bytes.u32(60) == otaCrc(bytes, 60)) { "固件头、目标型号、版本或 CRC 无效" }
    return D3OtaHeader(bytes.copyOf(), 1, 0, OTA_TARGET, size.toInt(), bytes.u32(24), bytes.u32(28),
        bytes.copyOfRange(36, 36 + nameLength).toString(Charsets.US_ASCII), bytes.u32(60))
}

internal fun D3OtaImage.chunk(offset: Int, length: Int): ByteArray {
    require(length in 4..96 && length % 4 == 0 && offset % 4 == 0 &&
        offset in 0..image.size - length) { "升级分片越界或未对齐" }
    return ByteArray(12 + length).apply {
        this[0] = 1
        putLittleEndian(2, length.toLong(), 2)
        putLittleEndian(4, header.headerCrc, 4)
        putLittleEndian(8, offset.toLong(), 4)
        image.copyInto(this, 12, offset, offset + length)
    }
}

internal fun D3OtaHeader.finishPayload(mode: Int) = ByteArray(8).apply {
    require(mode in 0..1)
    this[0] = 1
    this[1] = mode.toByte()
    putLittleEndian(4, headerCrc, 4)
}

internal fun D3OtaAvailability.matchTarget(image: D3OtaImage, device: D3Identity) {
    val h = image.header
    require(device.hardware == h.hardware && device.revision == h.revision &&
        hardware == h.hardware && revision == h.revision && target == h.target && activeBase == h.target &&
        maxImage >= h.size.toLong() && headerBytes == OTA_HEADER) { "这份固件与当前手表目标不匹配" }
}

internal fun D3OtaAvailability.matchImage(image: D3OtaImage) {
    require(manifest?.bytes?.contentEquals(image.header.bytes) == true) {
        "手表已认领其他镜像，请先核对或明确中止旧任务"
    }
    require(confirmed in 0..image.image.size && confirmed % 4 == 0) { "手表确认偏移无效" }
}

internal class D3OtaTransfer(
    private val request: suspend (D3Command, ByteArray) -> D3OtaAvailability,
    private val safetyCheck: suspend () -> Unit = {},
) {
    private suspend fun await(current: D3OtaAvailability, waiting: Set<Int>): D3OtaAvailability =
        if (current.state !in waiting) current else withTimeoutOrNull(60_000L) {
            var next = current
            while (next.state in waiting) {
                delay(500L)
                safetyCheck()
                next = request(D3Command.OTA_QUERY, byteArrayOf())
            }
            next
        } ?: error("升级阶段等待超时，重新查询手表状态")

    suspend fun transfer(image: D3OtaImage, device: D3Identity, sameBoot: Boolean): D3OtaAvailability {
        var remote = request(D3Command.OTA_QUERY, byteArrayOf())
        require(remote.has(OTA_RECEIVE) && remote.has(OTA_VERIFY)) { "手表未开放传输与整包校验" }
        remote.matchTarget(image, device)
        if (remote.manifest == null) {
            require(remote.state == 1 && remote.reason == 0 && device.firmware != image.header.firmware) {
                "手表当前无法开始升级，请检查状态或固件版本"
            }
            safetyCheck()
            remote = request(D3Command.OTA_BEGIN, image.header.bytes)
        } else {
            remote.matchImage(image)
            require(remote.has(if (sameBoot) OTA_LINK_RESUME else OTA_POWER_RESUME)) { "手表未开放本次断点续传能力" }
        }

        remote = await(remote, setOf(2))
        remote.matchImage(image)
        while (remote.state == 3 && remote.confirmed < image.image.size) {
            require(remote.has(OTA_RECEIVE) && remote.reason == 0 && remote.maxChunk in 4..96) { "手表停止接收升级数据" }
            safetyCheck()
            val offset = remote.confirmed
            val length = minOf(remote.maxChunk, image.image.size - offset) / 4 * 4
            remote = request(D3Command.OTA_CHUNK, image.chunk(offset, length))
            remote.matchImage(image)
            require(remote.confirmed == offset + length) { "手表确认偏移与本次分片不一致，已暂停" }
        }
        if (remote.state == 3) {
            require(remote.confirmed == image.image.size && remote.has(OTA_VERIFY) && remote.reason == 0) {
                "手表尚未接收完整文件"
            }
            safetyCheck()
            remote = request(D3Command.OTA_FINISH, image.header.finishPayload(0))
        }
        remote = await(remote, setOf(4))
        remote.matchImage(image)
        require(remote.state == 5 && remote.confirmed == image.image.size) { "手表未确认整包校验通过" }
        return remote
    }
}
