package com.team.smartwatch

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

private const val LIVE_SNAPSHOT_MAX_AGE_MS = 45_000L

internal data class D3Snapshot(
    val status: D3Status,
    val receivedAtMs: Long,
    val receivedElapsedMs: Long,
) {
    fun isFresh(nowElapsedMs: Long): Boolean =
        nowElapsedMs - receivedElapsedMs in 0L..LIVE_SNAPSHOT_MAX_AGE_MS
}

/** D3 state is scoped to the ready serial channel. Screens only display verified replies. */
internal class D3Watch(
    private val scope: CoroutineScope,
    private val client: D3Client,
    private val available: () -> Boolean,
    unconfirmedBeforeConnect: Boolean,
    private val onUnconfirmedChanged: (Boolean) -> Unit,
    val diagnostics: D3CalibrationDiagnostics? = null,
    private val featureStore: D3FeatureStore = D3FeatureStore(),
    private val safetyForeground: () -> Boolean = { true },
    private val safetyMonitorActive: () -> Boolean = { false },
    private val liveSms: LiveSosSms? = null,
    private val rememberSafety: suspend (String, D3SafetyQueue) -> D3SafetyQueue = { _, queue -> queue },
    private val recordHealth: ((String, Long, Long?, Long?) -> Unit)? = null,
    private val safetyAlert: ((String, Long, Long, Boolean) -> Unit)? = null,
) {
    private data class DeferredAction(
        val keepSnapshot: Boolean, val history: Boolean, val run: suspend () -> Unit,
    )

    private var job: Job? = null
    private var polling by mutableStateOf(false)
    private var deferredAction by mutableStateOf<DeferredAction?>(null)
    val waitingForInteraction: Boolean get() = deferredAction != null
    private var connected = true
    private var initialized = false
    private var unconfirmed = unconfirmedBeforeConnect
    private var rawUsed = false
    private var servicesProbed by mutableStateOf(false)
    private var services by mutableStateOf<D3Services?>(null)
    val alarmCapabilityKnown get() = identity != null && servicesProbed
    val canReadDailyAlarm get() = identity != null && services?.supports(D3Command.GET_ALARM) == true
    val alarmPending get() = identity?.uid?.let { featureStore.unconfirmedAlarms.containsKey(it) } == true
    val weatherCapabilityKnown get() = identity != null && servicesProbed
    val canSendWeather get() = identity != null && services?.supports(D3Command.SET_WEATHER) == true
    var dailyAlarm by mutableStateOf<D3AlarmReadback?>(null)
        private set
    var dailyAlarmMessage by mutableStateOf<String?>(null)
        private set
    private var weatherAttempted by mutableStateOf<CurrentWeather?>(null)
    private var weatherAcknowledgedUntil by mutableStateOf<Long?>(null)
    var weatherSyncMessage by mutableStateOf<String?>(null)
        private set
    var health by mutableStateOf<D3Health?>(null)
        private set
    var healthSupported by mutableStateOf<Boolean?>(null)
        private set
    var healthMessage by mutableStateOf("等待读取手表健康详情")
        private set
    var ota by mutableStateOf<D3OtaAvailability?>(null)
        private set
    var otaBusy by mutableStateOf(false)
        private set
    private val otaConnection = Any()
    var otaMessage by mutableStateOf("请先查询手表")
        private set
    var safetyQueue by mutableStateOf<D3SafetyQueue?>(null)
        private set
    var safetySupported by mutableStateOf<Boolean?>(null)
        private set
    var safetyCurrent by mutableStateOf(false)
        private set
    var safetyMessage by mutableStateOf("等待手表 SOS 查询")
        private set
    var hasSafetyAttention by mutableStateOf(false)
        private set
    var autoSmsMessage by mutableStateOf<String?>(null)
        private set
    private val autoSmsGate = LiveSosSmsGate()
    private val alertGate = LiveSosSmsGate()
    private val visibleAlerts = mutableSetOf<Pair<Long, Long>>()
    private fun canReceiveSafety() = safetyForeground() || safetyMonitorActive()
    private var safetySession = 0L
    private data class PendingSafetySms(
        val activation: Long, val epoch: Long, val events: List<D3SafetyEvent>, var body: Deferred<String>? = null,
    )
    private var safetyScreenVisible = false
    private val pendingSafetySms = mutableListOf<PendingSafetySms>()
    private val triedAcks = mutableSetOf<Pair<Long, Long>>()

    private var settingsOwner: String? = null
    var reminderSettings by mutableStateOf<D3ReminderSettings?>(null)
        private set
    var settingsSupported by mutableStateOf<Boolean?>(null)
        private set
    var settingsMessage by mutableStateOf("请先读取手表设置")
        private set
    val settingsConfirmationRequired: Boolean
        get() = identity?.uid?.let { featureStore.unconfirmedSettings.containsKey(it) } == true
    var historySupported by mutableStateOf<Boolean?>(null)
        private set
    var historyLoading by mutableStateOf(false)
        private set
    var busy by mutableStateOf(false)
        private set
    var identity by mutableStateOf<D3Identity?>(null)
        private set
    var snapshot by mutableStateOf<D3Snapshot?>(null)
        private set
    val status: D3Status? get() = snapshot?.status
    var message by mutableStateOf("等待 BLE 串口就绪")
        private set
    var timeResult by mutableStateOf<String?>(
        if (unconfirmedBeforeConnect) "上次校时结果待确认。重连后读取手表时间" else null,
    )
        private set
    var timeAcknowledged by mutableStateOf<Long?>(null)
        private set
    val canRefresh: Boolean get() = connected && available() && !busy
    val canInteract: Boolean get() = connected && !waitingForInteraction && (polling || canRefresh)
    val canSetTime: Boolean get() = canInteract && !unconfirmed && status != null &&
        identity?.supports(D3Command.SET_TIME) == true

    fun transportReady() {
        if (initialized || !canRefresh) return
        initialized = true
        perform {
            // 若上次写入结果未知，本次先读回供用户确认。
            val verifyPreviousCalibration = unconfirmed
            waitForQuietLink()
            queryStatus()
            if (!verifyPreviousCalibration && connected && available() &&
                identity?.supports(D3Command.SET_TIME) == true
            ) {
                calibrateTime(automatic = true)
            }
        }
    }

    fun refresh() = perform {
        if (rawUsed) waitForQuietLink()
        queryStatus()
    }

    fun testStopRecovery() {
        val watchUid = identity?.uid ?: return
        if (diagnostics == null || !connected || hasSafetyAttention) return
        perform(keepSnapshotOnFailure = true) {
            check(identity?.uid == watchUid && !hasSafetyAttention) { "请确认手表连接且无活动 SOS" }
            message = "STOP 测试 · 保持连接，等待 35 秒"
            client.trace("STOP 测试 · 开始通信静默 35 秒")
            // Busy holds the shared request lane so status, SOS and weather polling cannot wake the UART.
            delay(35_000L)
            check(identity?.uid == watchUid && !client.needsIdentity) { "连接已变化，请重新开始 STOP 测试" }
            client.trace("STOP 测试 · 静默结束，发送只读状态请求")
            val (reply, _) = queryStatus(keepSnapshot = true)
            message = if (reply.retransmitted) "STOP 测试 · 重发后读到状态" else "STOP 测试 · 首发读到状态"
            client.trace(message)
        }
    }

    fun autoRefresh() {
        val canReadStatus = identity?.supports(D3Command.STATUS) ?: (snapshot != null)
        if (rawUsed || unconfirmed || !canReadStatus) return
        perform(keepSnapshotOnFailure = true, passive = true) { queryStatus(keepSnapshot = true) }
    }

    private suspend fun waitForQuietLink() {
        // The phone cannot see bytes still queued on the UART bridge, including after process death.
        message = "等待串口静默（5.5 秒）"
        client.trace("开始 5500 ms 恢复静默")
        delay(5_500L)
        client.trace("恢复静默结束")
        rawUsed = false
    }

    private suspend fun ensureIdentity(keepSnapshot: Boolean = false) {
        if (identity != null && !client.needsIdentity) return
        identity = null
        if (!keepSnapshot) snapshot = null
        servicesProbed = false
        services = null
        client.newSession()
        dailyAlarm = null
        weatherAttempted = null
        weatherAcknowledgedUntil = null
        weatherSyncMessage = null
        message = "正在读取设备信息"
        val reply = client.request(D3Command.INFO)
        identity = d3Identity(reply.payload)
    }

    private suspend fun queryStatus(keepSnapshot: Boolean = false): Pair<D3Reply, D3Status> {
        ensureIdentity(keepSnapshot)
        require(identity?.supports(D3Command.STATUS) == true) { "手表未声明状态查询能力" }
        message = "正在查询手表状态"
        if (!keepSnapshot) snapshot = null
        val reply = client.request(D3Command.STATUS)
        val fresh = d3Status(reply.payload)
        snapshot = D3Snapshot(fresh, reply.received.unixMs, reply.received.elapsedMs)
        identity?.uid?.let { uid ->
            fun freshValue(reading: D3Reading) = reading.value?.takeIf {
                reading.state == D3DataState.VALID &&
                    reading.ageMs?.let { it + reply.elapsedMs.coerceAtLeast(0L) < 1_000L } == true
            }
            recordHealth?.invoke(uid, reply.received.unixMs, freshValue(fresh.heart), freshValue(fresh.oxygen))
        }
        message = "已读取手表状态"
        if (unconfirmed) {
            setUnconfirmed(false)
            val offset = fresh.time.value?.minus(Math.floorDiv(reply.received.unixMs, 1000L))
            timeResult = when {
                offset == null -> "手表当前时间不可用，可重新发起校时"
                kotlin.math.abs(offset) <= 2L -> "当前时间已核对（偏差 $offset 秒）。上次校时结果待确认"
                else -> "上次校时结果待确认。已读回当前时间，偏差 $offset 秒，可重新校时"
            }
        }
        return reply to fresh
    }

    fun calibrate() {
        if (!canSetTime) return
        perform {
            if (!unconfirmed && status != null && identity?.supports(D3Command.SET_TIME) == true) {
                calibrateTime(automatic = false)
            }
        }
    }

    private suspend fun calibrateTime(automatic: Boolean) {
        // If there is only one sequence left, start a new session for both calibration requests.
        if (client.remainingSequences < 2) {
            identity = null
            ensureIdentity()
            require(identity?.supports(D3Command.SET_TIME) == true &&
                identity?.supports(D3Command.STATUS) == true) { "手表不支持校时或读回" }
        }
        timeAcknowledged = null
        val prefix = if (automatic) "自动校时 · " else ""
        timeResult = prefix + "正在发送手机当前时间"
        var requested = 0L
        try {
            val fault = if (automatic) D3Fault.NONE else diagnostics?.consume() ?: D3Fault.NONE
            val set = client.request(D3Command.SET_TIME, fault) { sent ->
                requested = Math.floorDiv(sent.unixMs, 1000L)
                d3TimePayload(requested).also { setUnconfirmed(true) }
            }
            timeAcknowledged = d3StoredTime(set.payload, requested)
            timeResult = prefix + "设备已应答，正在读取当前时间"
            val (read, fresh) = queryStatus()
            val report = d3TimeVerification(set, read, fresh)
            client.trace("校时时序 t0=${set.sent.elapsedMs} t1=${set.received.elapsedMs} " +
                "t2=${read.sent.elapsedMs} t3=${read.received.elapsedMs}")
            timeResult = prefix + when (report.outcome) {
                D3TimeCheck.VERIFIED -> "低延迟校时已验证（偏差 ${report.offsetSeconds} 秒）"
                D3TimeCheck.REVIEW_DELAY -> "当前时间已核对。校时用时较长或手机时间有变化，待复核（偏差 ${report.offsetSeconds} 秒）"
                D3TimeCheck.DIFFERENT -> "读回偏差 ${report.offsetSeconds} 秒，超过 2 秒"
                D3TimeCheck.UNKNOWN -> "校时结果待确认，手表未返回有效时间"
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: RuntimeException) {
            if (unconfirmed) {
                timeResult = prefix + "校时结果待确认。${error.message.orEmpty()}"
                if (connected && available() && error !is D3WriteFailed) {
                    try {
                        queryStatus()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (readError: RuntimeException) {
                        if (readError is D3DeviceError && readError.code == 4) identity = null
                        message = "当前时间未读到，请查询状态或重连"
                    }
                }
            } else {
                timeResult = prefix + "校时未开始。${error.message.orEmpty()}"
            }
        }
    }

    fun loadReminderSettings() {
        val uid = identity?.uid ?: return
        perform(keepSnapshotOnFailure = true) {
            settingsMessage = "正在读取手表提醒设置"
            try {
                val current = readReminderSettings(uid)
                val pending = featureStore.unconfirmedSettings.remove(uid)
                settingsMessage = when {
                    pending == null -> "已读取手表设置"
                    pending == current.values -> "已读回，上次提交值与手表一致"
                    else -> "已读回，手表值与上次提交不同，请核对"
                }
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                settingsMessage = featureError(error, D3Command.GET_SETTINGS)
            }
        }
    }

    fun saveReminderSettings(values: D3ReminderValues) {
        val uid = identity?.uid ?: return
        val baseline = reminderSettings?.takeIf { settingsOwner == uid } ?: return
        if ((values == baseline.values && baseline.persistedFlags == 3) || values.delaySeconds !in baseline.delay || values.activityMinutes !in baseline.activity ||
            featureStore.unconfirmedSettings.containsKey(uid)) return
        perform(keepSnapshotOnFailure = true) {
            settingsMessage = "正在保存，请等待手表回读"
            var commitAcknowledged = false
            try {
                prepareExtension(uid)
                featureStore.unconfirmedSettings[uid] = values
                val committed = d3ReminderSettings(client.request(
                    D3Command.SET_SETTINGS, attempts = 1, attemptTimeoutMs = 4_500L,
                ) { baseline.writePayload(values) }.payload)
                commitAcknowledged = true
                val confirmed = readReminderSettings(uid)
                featureStore.unconfirmedSettings.remove(uid)
                settingsMessage = if (committed == confirmed && confirmed.values == values && confirmed.persistedFlags == 3) {
                    "已保存 · 独立回读一致"
                } else {
                    "读回与提交不一致，请核对手表设置"
                }
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                val rejected = !commitAcknowledged && error is D3DeviceError && error.code in listOf(1, 2, 3, 6, 11)
                if (rejected) featureStore.unconfirmedSettings.remove(uid)
                settingsMessage = if (featureStore.unconfirmedSettings.containsKey(uid)) {
                    "保存结果待确认，请先读取手表设置"
                } else {
                    error.message ?: "保存失败"
                }
                if (rejected && error.code == 11) {
                    try {
                        readReminderSettings(uid)
                        settingsMessage = "手表设置已被修改，已读回当前值，请核对后再保存"
                    } catch (readError: RuntimeException) {
                        if (readError is CancellationException) throw readError
                        reminderSettings = null
                        settingsMessage = "设置有冲突，当前值读取失败，请重试读取"
                    }
                }
            }
        }
    }

    private suspend fun readReminderSettings(uid: String): D3ReminderSettings =
        readExtension(uid, D3Command.GET_SETTINGS) { d3ReminderSettings(it) }.also {
            settingsOwner = uid
            reminderSettings = it
            settingsSupported = true
        }

    fun readHistory(filter: D3HistoryFilter, restart: Boolean = false) {
        val device = identity ?: return
        if (!canInteract || historySupported == false) return
        val existing = featureStore.history?.takeIf { it.device.uid == device.uid && it.filter == filter }
        if (!restart && existing?.let { it.complete || it.expired } == true) return
        val read = existing?.takeUnless { restart } ?: D3HistoryRead(device, filter)
        perform(keepSnapshotOnFailure = true, history = true) {
            featureStore.history = read
            historyLoading = true
            read.message = "正在查询手表历史"
            try {
                while (!read.complete) {
                    val cursor = read.position
                    val page = readExtension(device.uid, D3Command.GET_HISTORY, payload = {
                        d3HistoryRequest(filter, cursor, services?.historyPageLimit ?: 7)
                    }) {
                        d3HistoryPage(it, filter, cursor, services?.historyPageLimit ?: 7)
                    }
                    historySupported = true
                    read.accept(page)
                    yield()
                }
            } catch (error: RuntimeException) {
                if (error is CancellationException) {
                    read.message = "历史读取已暂停，可继续"
                    throw error
                }
                if (error is D3DeviceError && error.code == 12) read.expired = true
                read.message = featureError(error, D3Command.GET_HISTORY)
            } finally {
                historyLoading = false
            }
        }
    }

    fun pauseHistory() {
        if (deferredAction?.history == true) deferredAction = null
        if (historyLoading) job?.cancel()
    }

    private fun featureError(error: RuntimeException, command: D3Command): String {
        if (error is D3DeviceError && error.code == 3) {
            if (command == D3Command.GET_SETTINGS) settingsSupported = false else historySupported = false
            return "当前手表固件不支持此功能"
        }
        return error.message ?: "请求失败，请重试"
    }

    private suspend fun prepareExtension(uid: String) {
        if (rawUsed) waitForQuietLink()
        ensureIdentity(keepSnapshot = true)
        check(identity?.uid == uid) { "手表身份已变化，请重新打开功能" }
    }

    private suspend fun <T> readExtension(
        uid: String,
        command: D3Command,
        payload: () -> ByteArray = { byteArrayOf() },
        decode: (ByteArray) -> T,
    ): T = decode(readExtensionReply(uid, command, payload).payload)

    private suspend fun prepareExtensionServices(uid: String) {
        prepareExtension(uid)
        if (!servicesProbed) {
            services = try {
                d3Services(client.request(D3Command.GET_SERVICES).payload)
            } catch (error: D3DeviceError) {
                if (error.code != 3) throw error
                null
            }
            servicesProbed = true
            // GetServices may have consumed the last sequence of this session.
            prepareExtension(uid)
        }
    }

    private suspend fun readExtensionReply(
        uid: String,
        command: D3Command,
        payload: () -> ByteArray = { byteArrayOf() },
        attempts: Int = 3,
    ): D3Reply = withTimeoutOrNull(20_000L) {
        suspend fun read(): D3Reply {
            prepareExtensionServices(uid)
            if (services?.supports(command) == false) throw D3DeviceError(3)
            return client.request(command, attempts = attempts) { payload() }.also { it.payload.checkReply() }
        }
        try {
            read()
        } catch (error: D3DeviceError) {
            if (error.code != 4) throw error
            identity = null
            prepareExtension(uid)
            queryStatus(keepSnapshot = true)
            read()
        }
    } ?: throw D3ResponseTimeout()

    private suspend fun readDailyAlarm(uid: String): D3AlarmReadback =
        readExtension(uid, D3Command.GET_ALARM, decode = ::d3Alarm).also { dailyAlarm = it }

    fun loadDailyAlarm() {
        val uid = identity?.uid ?: return
        if (alarmCapabilityKnown && !canReadDailyAlarm) return
        perform(keepSnapshotOnFailure = true) {
            dailyAlarmMessage = "正在读取手表闹钟"
            try {
                val result = readDailyAlarm(uid)
                val pending = featureStore.unconfirmedAlarms.remove(uid)
                dailyAlarmMessage = when {
                    pending == null -> "已读回手表闹钟"
                    result.value == pending && result.persisted -> "已保存 · 手表回读一致"
                    else -> "手表读回与上次提交不同，请核对后再保存"
                }
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                dailyAlarmMessage = error.message ?: "读取失败，请重试"
            }
        }
    }

    fun saveDailyAlarm(value: DailyWatchAlarm, baseline: D3AlarmReadback) {
        val uid = identity?.uid ?: return
        if (!canReadDailyAlarm || alarmPending || dailyAlarm != baseline) return
        perform(keepSnapshotOnFailure = true) {
            dailyAlarmMessage = "正在保存手表闹钟"
            var commitAcknowledged = false
            try {
                prepareExtensionServices(uid)
                check(canReadDailyAlarm && dailyAlarm == baseline) { "请先重新读取手表闹钟" }
                if (value.enabled) {
                    val (_, status) = queryStatus(keepSnapshot = true)
                    check(identity?.uid == uid && dailyAlarm == baseline) { "连接已变化，请重新读取闹钟" }
                    check(status.time.state == D3DataState.VALID) { "手表时间无效，请先校时再开启闹钟" }
                }
                featureStore.unconfirmedAlarms[uid] = value
                val saved = d3Alarm(client.request(D3Command.SET_ALARM, attempts = 2, attemptTimeoutMs = 4_500L) {
                    value.writePayload(baseline.generation)
                }.payload)
                commitAcknowledged = true
                val read = readDailyAlarm(uid)
                featureStore.unconfirmedAlarms.remove(uid)
                dailyAlarmMessage = if (saved.value == value && saved.persisted && read == saved)
                    "已保存 · 手表回读一致" else "回读与提交不一致，请核对手表闹钟"
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                val rejection = (error as? D3DeviceError)?.code?.takeIf { !commitAcknowledged }
                val rejected = rejection in listOf(1, 2, 3, 6, 11)
                if (rejected) featureStore.unconfirmedAlarms.remove(uid)
                dailyAlarmMessage = when {
                    rejected && rejection == 11 -> {
                        dailyAlarm = null
                        val fresh = try { readDailyAlarm(uid) } catch (readError: RuntimeException) {
                            if (readError is CancellationException) throw readError
                            null
                        }
                        if (fresh != null) "手表设置已变化，请核对读回值后再保存"
                        else "设置冲突，请先重新读取手表闹钟"
                    }
                    alarmPending -> "保存结果待确认，请先读取手表闹钟"
                    else -> error.message ?: "闹钟保存失败"
                }
            }
        }
    }

    fun weatherStatus(now: Long): String? = when {
        weatherAcknowledgedUntil?.let { now >= it } == true -> "手表天气数据已过期"
        else -> weatherSyncMessage
    }

    fun maySendWeather(weather: CurrentWeather) = canSendWeather && weatherAttempted != weather

    fun sendCurrentWeather(weather: CurrentWeather) {
        val uid = identity?.uid ?: return
        if (!canRefresh || weatherAttempted == weather || servicesProbed && !canSendWeather) return
        // Leave time for same-frame retries so a received TTL stays within source freshness.
        if (weather.toWatchWeather(System.currentTimeMillis() + 9_000L) == null) return
        perform(keepSnapshotOnFailure = true, passive = true) {
            try {
                prepareExtensionServices(uid)
                if (!canSendWeather) return@perform
                val now = System.currentTimeMillis()
                val payload = weather.toWatchWeather(now + 9_000L) ?: return@perform
                weatherAttempted = weather
                weatherAcknowledgedUntil = null
                weatherSyncMessage = "正在同步到手表"
                val confirmed = withTimeoutOrNull(9_000L) {
                    // D3Client reuses the original sequence and encoded frame for its retries.
                    checkWeatherReply(client.request(D3Command.SET_WEATHER, attempts = 2) { payload.encodeWeather() }.payload)
                    true
                }
                if (confirmed != true) throw D3ResponseTimeout()
                weatherAcknowledgedUntil = now + payload.ttlMinutes * 60_000L
                weatherSyncMessage = "已同步到手表 · 手表已收到天气"
            } catch (error: CancellationException) {
                throw error
            } catch (error: RuntimeException) {
                if (error is D3DeviceError && error.code == 4) identity = null
                weatherSyncMessage = if (error is D3ResponseTimeout || error is D3WriteFailed)
                    "同步结果待确认 · 重连后重新同步"
                    else "同步失败 · ${error.message ?: "应答异常"}"
            }
        }
    }

    fun pollHealth() {
        val uid = identity?.uid ?: return
        if (healthSupported == false) return
        perform(keepSnapshotOnFailure = true, passive = true) {
            try {
                val reply = readExtensionReply(uid, D3Command.GET_HEALTH, attempts = 1)
                val reading = d3Health(reply)
                health = reading
                recordHealth?.invoke(uid, reply.received.unixMs,
                    reading.readingAt(reading.heart, reply.received.elapsedMs).value,
                    reading.readingAt(reading.oxygen, reply.received.elapsedMs).value)
                healthSupported = true
                healthMessage = "已读取手表健康详情"
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                health = null
                if (error is D3DeviceError && error.code == 3) healthSupported = false
                healthMessage = error.message ?: "健康详情读取失败"
            }
        }
    }

    fun queryOtaAvailability() {
        otaOperation("正在查询升级能力") { uid ->
            val remote = requestOta(uid, D3Command.OTA_QUERY)
            val installing = featureStore.otaInstall?.takeIf { it.uid == uid && it.connection !== otaConnection }
            otaMessage = when {
                installing != null && remote.state == 8 && identity?.firmware == installing.header.firmware &&
                    (remote.manifest?.bytes?.contentEquals(installing.header.bytes) != false) -> {
                    featureStore.otaInstall = null
                    "升级成功 · 已读回 ${installing.header.firmware}"
                }
                installing != null && remote.state == 9 &&
                    (remote.manifest?.bytes?.contentEquals(installing.header.bytes) != false) -> {
                    featureStore.otaInstall = null
                    "手表报告安装失败 · 错误 ${remote.lastError}"
                }
                installing != null -> "安装结果待确认 · ${remote.statusLabel} · 实际版本 ${identity?.firmware}"
                remote.capabilities == 0L -> "手表当前未开放无线升级"
                else -> "已读取升级状态 · ${remote.statusLabel}"
            }
        }
    }

    fun transferOta(file: D3OtaSelection) {
        if (identity?.uid != file.uid) return
        otaOperation("准备传输固件") { uid ->
            val status = queryStatus(keepSnapshot = true)
            val latest = checkNotNull(snapshot)
            val device = checkNotNull(identity)
            checkOtaSafety(uid)
            val epoch = safetyQueue?.epoch.takeIf { safetyCurrent }
            val sameBoot = featureStore.otaCheckpoint?.takeIf { it.uid == uid }?.sameBoot(latest, epoch, otaConnection) == true
            val checkpoint = D3OtaCheckpoint(uid, epoch, status.second.uptimeMs, latest.receivedElapsedMs, otaConnection)
            var nextSafetyCheck = android.os.SystemClock.elapsedRealtime() + 1_500L
            val transfer = D3OtaTransfer(
                request = { command, bytes ->
                    if (command == D3Command.OTA_BEGIN) featureStore.otaCheckpoint = checkpoint
                    requestOta(uid, command, bytes)
                },
                safetyCheck = {
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now >= nextSafetyCheck) {
                        checkOtaSafety(uid)
                        nextSafetyCheck = now + 1_500L
                    }
                },
            )
            transfer.transfer(file.image, device, sameBoot)
            featureStore.otaCheckpoint = checkpoint
            otaMessage = "手表已完成整包校验 · 请单独确认安装"
        }
    }

    fun installOta(file: D3OtaSelection) {
        if (identity?.uid != file.uid) return
        otaOperation("正在核对安装条件") { uid ->
            check(featureStore.otaInstall == null) { "请先核对上一次安装结果" }
            val remote = requestOta(uid, D3Command.OTA_QUERY)
            remote.matchTarget(file.image, checkNotNull(identity))
            remote.matchImage(file.image)
            check(remote.state == 5 && remote.reason == 0 && remote.has(OTA_INSTALL) &&
                remote.confirmed == file.image.header.size) { "手表尚未达到安装条件" }
            val (reply, fresh) = queryStatus(keepSnapshot = true)
            check(fresh.voltage.value?.let { it >= 3650 } == true &&
                fresh.voltage.ageMs?.let { it + reply.elapsedMs.coerceAtLeast(0L) <= 5_000L } == true) {
                "安装需要手表有效电压至少 3650 mV，请先充电或刷新"
            }
            checkOtaSafety(uid)
            featureStore.otaInstall = D3OtaInstall(uid, file.image.header, otaConnection,
                android.os.SystemClock.elapsedRealtime() + 60_000L)
            otaMessage = "正在请求安装 · 断开后重新连接检查结果"
            try {
                val reply = requestOta(uid, D3Command.OTA_FINISH, file.image.header.finishPayload(1))
                check(reply.state in 6..8) { "安装结果待确认，请重新连接并查询" }
                otaMessage = "手表已受理安装 · 重连后核对版本"
            } catch (error: D3DeviceError) {
                // A direct firmware rejection is different from losing a reply during reboot.
                featureStore.otaInstall = null
                throw error
            }
        }
    }

    fun abortOta(expected: D3OtaHeader) {
        otaOperation("正在中止升级任务") { uid ->
            val remote = requestOta(uid, D3Command.OTA_QUERY)
            require(remote.has(OTA_RECEIVE) && remote.state in listOf(2, 3, 4, 5, 9) &&
                remote.manifest?.bytes?.contentEquals(expected.bytes) == true) { "手表上的升级任务已变化" }
            val after = requestOta(uid, D3Command.OTA_ABORT, expected.finishPayload(0))
            check(after.manifest == null) { "请重新查询并确认手表是否已释放镜像" }
            featureStore.otaCheckpoint = null
            featureStore.otaInstall = null
            otaMessage = "手表已确认中止升级任务"
        }
    }

    fun pauseOtaOperation() {
        if (otaBusy) job?.cancel()
    }

    private fun otaOperation(label: String, operation: suspend (String) -> Unit) {
        val uid = identity?.uid ?: return
        perform(keepSnapshotOnFailure = true) {
            otaBusy = true
            otaMessage = label
            try {
                operation(uid)
            } catch (cancelled: CancellationException) {
                otaMessage = "操作已暂停，重新查询手表确认进度"
                throw cancelled
            } catch (error: RuntimeException) {
                otaMessage = if (featureStore.otaInstall?.uid == uid)
                    "安装结果待确认，请重新连接并查询" else error.message ?: "升级操作未确认"
            } finally {
                otaBusy = false
            }
        }
    }

    private suspend fun requestOta(uid: String, command: D3Command, bytes: ByteArray = byteArrayOf()): D3OtaAvailability {
        val result = if (command == D3Command.OTA_QUERY)
            readExtension(uid, command, decode = ::d3OtaAvailability)
        else {
            prepareExtension(uid)
            require(services?.supports(D3Command.OTA_QUERY) != false) { "手表未开放无线升级" }
            d3OtaAvailability(client.request(command, attempts = 2, attemptTimeoutMs = 31_500L) { bytes }.payload)
        }
        ota = result
        return result
    }

    private suspend fun checkOtaSafety(uid: String) {
        if (safetySupported == false || services?.supports(D3Command.GET_SAFETY_EVENTS) == false) return
        try {
            receiveSafety(uid)
            check(safetyQueue?.events?.none { it.active } == true) { "手表有求助事件，升级已暂停" }
        } catch (error: D3DeviceError) {
            if (error.code != 3) throw error
            safetySupported = false
        }
    }

    fun pollSafety() {
        val uid = identity?.uid ?: return
        if (rawUsed || safetySupported == false || !canReceiveSafety()) return
        perform(keepSnapshotOnFailure = true, passive = true) {
            try {
                receiveSafety(uid)
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                if (error is D3DeviceError && error.code == 3 && safetySupported != true) safetySupported = false
                safetyCurrent = false
                safetyMessage = error.message ?: "SOS 查询失败，等待重新读取"
            }
        }
    }

    private suspend fun receiveSafety(uid: String) {
        val session = safetySession
        val wireQueue = querySafety(uid, returnWireQueue = true)
        val queue = checkNotNull(safetyQueue)
        if (session == safetySession && canReceiveSafety()) {
            updateSafetyAlerts(uid, queue)
            updateAutomaticSafetySms(uid, queue, wireQueue)
            hasSafetyAttention = queue.events.any {
                it.phase == 2 && it.active && liveSms?.attempted(uid, queue.epoch, it.id) != true
            }
        }
        val revisions = queue.events.map { it.id to it.revision }.toSet()
        triedAcks.retainAll(revisions)
        val pending = queue.events.firstOrNull { !it.acknowledged && (it.id to it.revision) !in triedAcks }
        if (pending != null && !waitingForInteraction && canReceiveSafety() &&
            services?.supports(D3Command.ACK_SAFETY_EVENT) != false) {
            triedAcks.add(pending.id to pending.revision)
            val confirmed = safetyMutation(uid, queue.epoch, pending, cancel = false)
            saveSafety(uid, queue.copy(events = queue.events.map { if (it.id == confirmed.id) confirmed else it }))
        }
    }

    private fun updateSafetyAlerts(uid: String, queue: D3SafetyQueue) {
        val notify = safetyAlert ?: return
        val previous = visibleAlerts.iterator()
        while (previous.hasNext()) {
            val (epoch, id) = previous.next()
            if (epoch != queue.epoch || queue.events.none { it.id == id && it.phase == 2 && it.active }) {
                notify(uid, epoch, id, false)
                previous.remove()
            }
        }
        for (event in alertGate.observe(1L, queue)) {
            notify(uid, queue.epoch, event.id, true)
            visibleAlerts += queue.epoch to event.id
        }
    }

    private suspend fun updateAutomaticSafetySms(uid: String, queue: D3SafetyQueue, wireQueue: D3SafetyQueue) {
        val sms = liveSms ?: return
        val activation = sms.activation()
        val candidates = autoSmsGate.observe(activation, queue)
        if (candidates.isNotEmpty()) {
            pendingSafetySms += PendingSafetySms(activation, queue.epoch, candidates)
            autoSmsMessage = "已接收 SOS，等待打开「手表 SOS」"
        }
        val waiting = pendingSafetySms.iterator()
        while (waiting.hasNext()) {
            val batch = waiting.next()
            val active = batch.events.filter { event ->
                wireQueue.events.any { it.id == event.id && it.revision == event.revision && it.phase == 2 && it.active } &&
                    queue.events.any { it.id == event.id && it.revision == event.revision && it.phase == 2 && it.active }
            }
            if (batch.activation != activation || batch.epoch != wireQueue.epoch || active.isEmpty()) {
                batch.body?.cancel()
                waiting.remove()
                autoSmsMessage = "求助或短信设置已变化，短信未提交"
                continue
            }
            if (!safetyScreenVisible || !safetyForeground() || waitingForInteraction) continue
            val preparation = batch.body
            if (preparation == null) {
                // Keep receiving and acknowledging watch events while Android obtains a location.
                batch.body = scope.async { sms.body() }
                autoSmsMessage = "正在获取位置并准备 SOS 短信"
                continue
            }
            if (!preparation.isCompleted) continue
            waiting.remove()
            // The preparation is complete and the current wire read just revalidated the event.
            val body = preparation.await()
            for (event in active) {
                val result = runCatching { sms.submit(activation, uid, batch.epoch, event.id, body) }
                    .getOrDefault("短信提交结果待确认，请在手机上核对")
                autoSmsMessage = "SOS #${event.id} · $result"
            }
        }
    }

    fun setSafetyScreenVisible(visible: Boolean) {
        safetyScreenVisible = visible
        if (!visible) stopSafetySmsPreparation()
    }

    private fun stopSafetySmsPreparation() {
        for (batch in pendingSafetySms) {
            batch.body?.cancel()
            batch.body = null
        }
        if (pendingSafetySms.isNotEmpty()) autoSmsMessage = "已接收 SOS，等待打开「手表 SOS」"
    }

    fun cancelSafety(epoch: Long, event: D3SafetyEvent) =
        actOnSafety(epoch, event, cancel = true)

    fun confirmSafetyAction(epoch: Long, event: D3SafetyEvent, openSystemPage: () -> Unit) =
        actOnSafety(epoch, event, cancel = false, openSystemPage)

    private fun actOnSafety(
        epoch: Long, event: D3SafetyEvent, cancel: Boolean, openSystemPage: (() -> Unit)? = null,
    ) {
        val uid = identity?.uid ?: return
        if (rawUsed || !safetyForeground() || !safetyCurrent || !event.active || !cancel && event.phase != 2) return
        perform(keepSnapshotOnFailure = true) {
            try {
                val queue = querySafety(uid)
                val latest = queue.events.firstOrNull { it.id == event.id }
                check(safetyForeground() && queue.epoch == epoch && latest != null &&
                    latest.revision == event.revision && latest.phase == event.phase && latest.active) {
                    "事件已变化，请重新确认"
                }
                if (cancel) {
                    val confirmed = safetyMutation(uid, epoch, latest, cancel = true)
                    saveSafety(uid, queue.copy(events = queue.events.map { if (it.id == confirmed.id) confirmed else it }))
                    safetyMessage = "手表已确认取消"
                } else {
                    openSystemPage?.invoke()
                }
            } catch (error: RuntimeException) {
                if (error is CancellationException) throw error
                safetyMessage = error.message ?: "操作结果待确认"
                safetyCurrent = false
            }
        }
    }

    private suspend fun querySafety(uid: String, returnWireQueue: Boolean = false): D3SafetyQueue {
        suspend fun fetch(): D3SafetyQueue {
            var epoch = 0L
            var cursor = 0L
            val events = mutableListOf<D3SafetyEvent>()
            do {
                val page = readExtension(uid, D3Command.GET_SAFETY_EVENTS,
                    payload = { d3SafetyQuery(epoch, cursor) }) { d3SafetyPage(it, epoch, cursor) }
                epoch = page.epoch
                check(canReceiveSafety()) { "手机 SOS 监听已暂停" }
                cursor = page.next
                events.addAll(page.events)
                require(events.size <= 8) { "SOS 队列超过设备容量" }
            } while (cursor != 0L)
            return D3SafetyQueue(epoch, events)
        }
        val queue = try {
            fetch()
        } catch (error: D3DeviceError) {
            if (error.code !in listOf(13, 15)) throw error
            fetch()
        }
        safetySupported = true
        val saved = saveSafety(uid, queue)
        safetyMessage = if (saved.events.isEmpty()) "手表暂无 SOS 事件" else "已读取手表 SOS 事件"
        safetyCurrent = true
        return if (returnWireQueue) queue else saved
    }

    private suspend fun saveSafety(uid: String, queue: D3SafetyQueue): D3SafetyQueue {
        val prior = safetyQueue
        val current = rememberSafety(uid, queue)
        if (prior?.epoch != current.epoch) triedAcks.clear()
        safetyQueue = current
        return current
    }

    private suspend fun safetyMutation(uid: String, epoch: Long, event: D3SafetyEvent, cancel: Boolean): D3SafetyEvent {
        val command = if (cancel) D3Command.CANCEL_SAFETY_EVENT else D3Command.ACK_SAFETY_EVENT
        prepareExtension(uid)
        if (services?.supports(command) == false) throw D3DeviceError(3)
        val reply = client.request(command, attempts = 1, attemptTimeoutMs = 4_500L) { d3SafetyMutation(epoch, event, cancel) }
        return d3SafetyMutationResult(reply.payload, epoch, event, cancel)
    }

    fun pauseSafetyUi() {
        safetyScreenVisible = false
        stopSafetySmsPreparation()
        deferredAction = null
        safetyCurrent = false
        hasSafetyAttention = false
    }

    fun pauseSafetyPolling() {
        safetySession++
        autoSmsGate.reset()
        alertGate.reset()
        pauseSafetyUi()
    }

    fun beforeRawOperation(): Boolean {
        if (!canRefresh) return false
        identity = null
        snapshot = null
        rawUsed = true
        health = null
        pauseSafetyPolling()
        pendingSafetySms.clear()
        autoSmsMessage = null
        message = "正在使用原始串口通道，可重新读取 D3 状态"
        return true
    }

    fun close() {
        connected = false
        pauseSafetyPolling()
        pendingSafetySms.clear()
        autoSmsMessage = null
        health = null
        job?.cancel()
        diagnostics?.select(D3Fault.NONE)
        client.trace(if (unconfirmed) "连接关闭 · 校时结果待确认" else "连接关闭")
        identity = null
        snapshot = null
        message = "BLE 已断开"
        if (unconfirmed) timeResult = "校时结果待确认。请重连后读取手表时间"
        busy = false
    }

    private fun setUnconfirmed(value: Boolean) {
        unconfirmed = value
        onUnconfirmedChanged(value)
    }

    private fun perform(
        keepSnapshotOnFailure: Boolean = false,
        passive: Boolean = false,
        history: Boolean = false,
        operation: suspend () -> Unit,
    ) {
        if (!canRefresh) {
            if (!passive && canInteract) deferredAction = DeferredAction(keepSnapshotOnFailure, history, operation)
            return
        }
        busy = true
        polling = passive
        job = scope.launch {
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: RuntimeException) {
                if (!keepSnapshotOnFailure) snapshot = null
                if (error is D3DeviceError && error.code == 4) identity = null
                if (connected) message = error.message ?: "D3 请求失败"
            } finally {
                val action = deferredAction
                deferredAction = null
                polling = false
                busy = false
                if (isActive && action != null) {
                    perform(keepSnapshotOnFailure = action.keepSnapshot, history = action.history, operation = action.run)
                }
            }
        }
    }
}
