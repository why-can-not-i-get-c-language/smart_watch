package com.team.smartwatch

import java.io.StringWriter
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll

internal suspend fun checkOfflineD3Features() = coroutineScope {
    fun hex(value: String) = checkNotNull(serialPayload(value, hex = true))
    fun frame(bytes: ByteArray): D3Frame {
        var result: D3Frame? = null
        D3FrameReader().feed(bytes, 0) { result = it }
        return checkNotNull(result)
    }
    val initialSettings = frame(hex("A5 5A 01 01 04 02 00 44 33 22 11 1B 00 00 01 03 00 00 07 00 00 00 1E 00 1E 00 00 00 1E 00 2C 01 1E 00 05 00 78 00 05 00 0F 47 B8 52")).payload
    val savedSettings = frame(hex("A5 5A 01 01 05 03 00 44 33 22 11 1B 00 00 01 03 00 00 08 00 00 00 3C 00 1E 00 01 00 1E 00 2C 01 1E 00 05 00 78 00 05 00 D7 AE 51 11")).payload
    val expectedWrite = hex("A5 5A 01 00 05 03 00 44 33 22 11 0C 00 01 00 3C 00 1E 00 01 00 07 00 00 00 3A C4 EB 0B")
    check(D3Frame(false, 5, 3, 0x11223344L,
        d3ReminderSettings(initialSettings).writePayload(D3ReminderValues(60, 30, true))).encode().contentEquals(expectedWrite))
    val historyPayload = frame(hex("A5 5A 01 01 06 02 00 28 11 26 20 2F 00 00 01 00 02 00 01 00 00 00 05 00 00 00 03 00 00 00 01 00 00 00 00 00 00 00 01 00 00 00 01 00 00 02 00 00 00 00 A9 09 6B 7B 00 00 00 02 00 01 ED 3A C2 FE")).payload
    check(d3HistoryPage(historyPayload, D3HistoryFilter.ALL, D3HistoryPosition(), 2).records.size == 2)
    check(D3Frame(false, 6, 3, 0x20261128L,
        d3HistoryRequest(D3HistoryFilter.ALL, D3HistoryPosition(1, 5, 3), 2)).encode().contentEquals(hex("A5 5A 01 00 06 03 00 28 11 26 20 10 00 01 00 02 00 03 00 00 00 05 00 00 00 01 00 00 00 15 69 CC 9A")))

    val store = D3FeatureStore()
    var settingsReply = initialSettings
    var writes = 0
    var alarm = byteArrayOf(0, 1, 0, 0, 0, 7, 0, 8, 0, 0, 0)
    var conflictAlarm = false
    var failAlarmRead = false
    var failSettings = false
    var conflictSettings = false
    var extended = false
    var historyResumed = false
    var rejectHistoryUntilNewSession = false
    var session = 0x1010L
    val historyRequests = mutableListOf<Long>()
    val commands = mutableListOf<D3Frame>()
    val clock = 1_795_219_200_000L
    fun client(): D3Client {
        lateinit var target: D3Client
        target = D3Client(write = { bytes ->
            val request = frame(bytes)
            commands.add(request)
            val reply = when (request.command) {
                1 -> ByteArray(23).apply {
                    this[1] = 1
                    this[17] = 7
                    this[21] = 1
                    this[22] = 'X'.code.toByte()
                }
                2 -> ByteArray(43)
                11 -> if (!extended) byteArrayOf(3) else ByteArray(33).apply {
                    this[1] = 1
                    this[7] = 128.toByte()
                    this[9] = 3
                    this[10] = 4
                    this[20] = 7
                }
                4 -> settingsReply
                5 -> {
                    writes++
                    check(request.payload.littleEndian(8, 4) == d3ReminderSettings(settingsReply).generation)
                    if (conflictSettings) byteArrayOf(11) else {
                        settingsReply = savedSettings
                        if (failSettings) byteArrayOf(10) else savedSettings
                    }
                }
                6 -> {
                    val cursor = request.payload.littleEndian(4, 4)
                    historyRequests.add(cursor)
                    when (cursor) {
                        0L -> historyPayload
                        3L -> if (rejectHistoryUntilNewSession) {
                            rejectHistoryUntilNewSession = false
                            byteArrayOf(4)
                        } else ByteArray(17).apply {
                            this[1] = 1
                            putLittleEndian(5, 1, 4)
                            putLittleEndian(9, 5, 4)
                            putLittleEndian(13, 5, 4)
                        }
                        5L -> if (!historyResumed) byteArrayOf(6) else ByteArray(32).apply {
                            this[1] = 1
                            this[3] = 1
                            this[4] = 1
                            putLittleEndian(5, 1, 4)
                            putLittleEndian(9, 5, 4)
                            putLittleEndian(17, 5, 4)
                            putLittleEndian(21, 1_795_881_600L, 4)
                            putLittleEndian(29, 2, 2)
                            this[31] = 1
                        }
                        else -> error("Unexpected cursor")
                    }
                }
                13 -> if (failAlarmRead) byteArrayOf(10) else alarm
                14 -> {
                    check(request.payload.size == 9 && request.payload.u8(0) == 1)
                    check(request.payload.littleEndian(5, 4) == d3Alarm(alarm).generation)
                    if (conflictAlarm) {
                        alarm[7]++
                        byteArrayOf(11)
                    } else {
                        alarm = byteArrayOf(0, 1, 1) + request.payload.copyOfRange(1, 5) +
                            byteArrayOf((request.payload.u8(5) + 1).toByte(), 0, 0, 0)
                        alarm
                    }
                }
                else -> error("Unexpected command")
            }
            target.receive(request.copy(response = true, payload = reply).encode())
            true
        }, clock = { D3Timestamp(0, clock) }, nextSessionId = { session++ }, responseTimeoutMs = 100L)
        return target
    }
    suspend fun finish() = coroutineContext.job.children.toList().joinAll()
    fun newWatch() = D3Watch(this, client(), { true }, false, {}, featureStore = store)

    var watch = newWatch()
    watch.refresh()
    finish()
    watch.loadReminderSettings()
    finish()
    check(watch.reminderSettings?.generation == 7L)
    val request = D3ReminderValues(60, 30, true)
    watch.saveReminderSettings(request)
    finish()
    check(watch.reminderSettings?.values == request && watch.settingsMessage.startsWith("已保存"))
    check(commands.takeLast(2).map { it.command } == listOf(5, 4) &&
        commands.last().sequence == commands[commands.lastIndex - 1].sequence + 1)
    conflictSettings = true
    watch.saveReminderSettings(request.copy(delaySeconds = 90))
    finish()
    check(watch.settingsMessage.contains("已被修改") && watch.reminderSettings?.values == request)
    conflictSettings = false
    failSettings = true
    watch.saveReminderSettings(request.copy(delaySeconds = 90))
    finish()
    check(watch.settingsConfirmationRequired)
    val before = writes
    watch.saveReminderSettings(request.copy(delaySeconds = 90))
    finish()
    check(writes == before)
    watch.loadReminderSettings()
    finish()
    check(!watch.settingsConfirmationRequired && watch.settingsMessage.contains("与上次提交不同"))

    rejectHistoryUntilNewSession = true
    watch.readHistory(D3HistoryFilter.ALL)
    finish()
    val history = checkNotNull(store.history)
    check(!history.complete && history.position.next == 5L && history.records.size == 2)
    check(historyRequests == listOf(0L, 3L, 3L, 5L))
    check(commands.filter { it.command == 6 }.map { it.session }.distinct().size == 2)
    watch.close()
    extended = true
    historyResumed = true
    watch = newWatch()
    watch.refresh()
    finish()
    watch.readHistory(D3HistoryFilter.ALL)
    finish()
    check(history.complete && history.records.map { it.id } == listOf(1L, 2L, 5L))
    fun currentAlarm() = checkNotNull(watch.dailyAlarm)
    watch.loadDailyAlarm()
    finish()
    val newAlarm = DailyWatchAlarm(false, 9, 30, 9)
    watch.saveDailyAlarm(newAlarm.copy(enabled = true), currentAlarm())
    finish()
    check(watch.dailyAlarmMessage?.contains("手表时间无效") == true && commands.last().command == 2)
    watch.saveDailyAlarm(newAlarm, currentAlarm())
    finish()
    check(currentAlarm().value == newAlarm && watch.dailyAlarmMessage?.startsWith("已保存") == true)
    check(commands.takeLast(2).map { it.command } == listOf(14, 13))
    conflictAlarm = true
    watch.saveDailyAlarm(newAlarm.copy(hour = 10), currentAlarm())
    finish()
    check(currentAlarm().generation == 10L && watch.dailyAlarmMessage?.contains("设置已变化") == true)
    conflictAlarm = false
    failAlarmRead = true
    watch.saveDailyAlarm(newAlarm.copy(hour = 11), currentAlarm())
    finish()
    check(watch.alarmPending && watch.dailyAlarmMessage?.contains("待确认") == true)
    failAlarmRead = false
    watch.loadDailyAlarm()
    finish()
    check(!watch.alarmPending && currentAlarm().value.hour == 11)
    val csv = StringWriter().also { exportD3HistoryCsv(history.device, history.records, it) }.toString()
    check(csv.contains("\"1\",\"1\",\"\",\"missing\"") && csv.contains("\"0\",\"steps\",\"PARTIAL\""))
}
