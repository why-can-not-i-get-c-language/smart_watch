package com.team.smartwatch

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield

internal suspend fun checkOfflineD3Live() = coroutineScope {
    fun frame(bytes: ByteArray): D3Frame {
        var result: D3Frame? = null
        D3FrameReader().feed(bytes, 0) { result = it }
        return checkNotNull(result)
    }
    fun reference(cmd: D3Command, seq: Int, bytes: ByteArray, hex: String) {
        check(D3Frame(false, cmd.wire, seq, 0x11223344, bytes).encode()
            .contentEquals(checkNotNull(serialPayload(hex, hex = true))))
    }
    val initial = D3SafetyEvent(1, 2, null, 10, 1, 2, 12)
    reference(D3Command.GET_HEALTH, 3, byteArrayOf(), "A5 5A 01 00 07 03 00 44 33 22 11 00 00 2A B8 F4 99")
    reference(D3Command.GET_SAFETY_EVENTS, 4, d3SafetyQuery(0, 0),
        "A5 5A 01 00 08 04 00 44 33 22 11 0C 00 01 03 00 00 00 00 00 00 00 00 00 00 48 20 E9 96")
    reference(D3Command.ACK_SAFETY_EVENT, 5, d3SafetyMutation(100, initial, false),
        "A5 5A 01 00 09 05 00 44 33 22 11 10 00 01 00 00 00 64 00 00 00 01 00 00 00 02 00 00 00 DA B2 07 9B")
    reference(D3Command.CANCEL_SAFETY_EVENT, 6, d3SafetyMutation(100, initial, true),
        "A5 5A 01 00 0A 06 00 44 33 22 11 10 00 01 01 00 00 64 00 00 00 01 00 00 00 02 00 00 00 49 76 0F 4F")

    var eventList = listOf(initial.copy(phase = 1, revision = 1, flags = 4))
    var epoch = 100L
    var joined = false
    var clock = 100L
    var healthGood = true
    var eventStore: D3SafetyQueue? = null
    var serviceBits = 0xff.toByte()
    var ackCount = 0
    var cancelCount = 0
    var statusQueries = 0
    var pollingStarted = CompletableDeferred<Unit>()
    var letPollFinish: CompletableDeferred<Unit>? = null
    fun encodedHealth() = ByteArray(33).apply {
        this[1] = 1
        this[2] = if (healthGood) 2 else 1
        this[3] = 1
        this[4] = if (healthGood) 6 else 1
        this[5] = if (healthGood) 3 else 0
        this[6] = 7
        if (healthGood) putLittleEndian(7, 730, 2)
        putLittleEndian(13, 10, 4)
        putLittleEndian(17, if (healthGood) 20 else 0xffff_ffff, 4)
        putLittleEndian(21, 0xffff_ffff, 4)
    }
    fun encodedPage(request: D3Frame): ByteArray {
        val cursor = request.payload.u32(8)
        val page = eventList.filter { it.id >= cursor }.take(3)
        val next = eventList.firstOrNull { page.isNotEmpty() && it.id > page.last().id }?.id ?: 0
        return ByteArray(29 + page.size * 24).apply {
            this[1] = 1
            this[2] = page.size.toByte()
            this[3] = if (next == 0L) 1 else 0
            putLittleEndian(5, epoch, 4)
            putLittleEndian(9, eventList.firstOrNull()?.id ?: 0, 4)
            putLittleEndian(13, eventList.lastOrNull()?.id ?: 0, 4)
            putLittleEndian(17, next, 4)
            page.forEachIndexed { index, event ->
                val i = 29 + 24 * index
                putLittleEndian(i, event.id, 4)
                putLittleEndian(i + 4, event.revision, 4)
                putLittleEndian(i + 16, event.updatedMs, 4)
                this[i + 20] = event.source.toByte()
                this[i + 21] = event.phase.toByte()
                this[i + 22] = event.flags.toByte()
            }
        }
    }
    fun client(): D3Client {
        lateinit var result: D3Client
        result = D3Client(write = { bytes ->
            val request = frame(bytes)
            val reply = when (request.command) {
                1 -> ByteArray(23).apply { this[1] = 1; this[17] = 7; this[21] = 1; this[22] = 'X'.code.toByte() }
                2 -> {
                    statusQueries++
                    ByteArray(43)
                }
                7 -> encodedHealth()
                8 -> {
                    letPollFinish?.let { gate ->
                        pollingStarted.complete(Unit)
                        gate.await()
                    }
                    encodedPage(request)
                }
                9, 10 -> {
                    val cancel = request.command == 10
                    val event = eventList.single { it.id == request.payload.u32(8) }
                    check(event.revision == request.payload.u32(12) && request.payload.u32(4) == epoch)
                    check(eventStore?.epoch == epoch && eventStore?.events?.any { it.id == event.id && it.revision == event.revision } == true)
                    val updated = if (cancel) {
                        cancelCount++
                        event.copy(revision = event.revision + 1, phase = 3, flags = 0, updatedMs = clock)
                    } else {
                        ackCount++
                        event.copy(flags = (event.flags or 2) and 7)
                    }
                    eventList = eventList.map { if (it.id == updated.id) updated else it }
                    ByteArray(21).apply {
                        this[1] = 1
                        this[2] = updated.phase.toByte()
                        this[3] = updated.flags.toByte()
                        putLittleEndian(5, epoch, 4)
                        putLittleEndian(9, event.id, 4)
                        putLittleEndian(13, updated.revision, 4)
                        putLittleEndian(17, updated.updatedMs, 4)
                    }
                }
                11 -> ByteArray(33).apply {
                    this[1] = 1
                    this[7] = 128.toByte()
                    this[9] = serviceBits
                    this[20] = 7
                }
                16 -> ByteArray(109).apply { this[1] = 1; this[3] = 1 }
                else -> error("Unexpected command")
            }
            result.receive(request.copy(response = true, payload = reply).encode())
            true
        }, clock = { D3Timestamp(clock, 1_795_219_200_000L) })
        return result
    }
    suspend fun finish() = coroutineContext.job.children.toList().joinAll()
    val submitted = mutableListOf<Pair<Long, Long>>()
    val alerts = mutableListOf<Triple<Long, Long, Boolean>>()
    var foreground = true
    var monitoring = false
    val locationStarted = CompletableDeferred<Unit>()
    var pendingLocation: CompletableDeferred<Unit>? = null
    var locationReads = 0
    val fakeSms = object : LiveSosSms {
        override fun activation() = 1L
        override suspend fun body(): String {
            locationReads++
            pendingLocation?.let {
                locationStarted.complete(Unit)
                it.await()
            }
            return "fake"
        }
        override fun submit(expectedActivation: Long, uid: String, epoch: Long, eventId: Long, body: String): String {
            check(expectedActivation == 1L && uid.isNotBlank() && body == "fake")
            submitted += epoch to eventId
            return "fake SMS submitted"
        }
    }
    fun watch() = D3Watch(this, client(), { true }, false, {}, safetyForeground = { foreground },
        safetyMonitorActive = { monitoring }, liveSms = fakeSms, rememberSafety = { _, queue ->
            mergeD3SafetyQueue(eventStore, queue).also { eventStore = it }
        }, safetyAlert = { uid, e, id, active ->
            check(uid.isNotBlank())
            alerts += Triple(e, id, active)
        })
    var watch = watch()
    watch.refresh()
    finish()
    watch.pollHealth()
    finish()
    val health = checkNotNull(watch.health)
    check(health.readingAt(health.heart, 1079).value == 730L && health.readingAt(health.heart, 1080).value == null)
    check(health.oxygen.value == null)
    check(d3Health(D3Reply(encodedHealth(), D3Timestamp(30, 0), D3Timestamp(80, 100_000), false))
        .ageAt(20, 82) == 72L)
    healthGood = false
    watch.pollHealth()
    finish()
    check(watch.health?.heart?.value == null && watch.health?.quality == 1)

    watch.pollSafety()
    finish()
    val counting = checkNotNull(watch.safetyQueue).events.single()
    check(counting.phase == 1 && counting.acknowledged && ackCount == 1 && submitted.isEmpty())
    watch.confirmSafetyAction(epoch, counting) { error("A countdown cannot open system UI") }
    finish()
    watch.pollSafety()
    finish()
    check(ackCount == 1)
    foreground = false
    watch.pauseSafetyUi()
    watch.setSafetyScreenVisible(true)
    eventList = listOf(initial, initial.copy(id = 2, phase = 3, flags = 2),
        initial.copy(id = 3, phase = 3, flags = 2), initial.copy(id = 4, phase = 3, flags = 2))
    // A stopped monitor must not do work when the UI is unavailable.
    watch.pollSafety()
    finish()
    check(ackCount == 1 && alerts.isEmpty())
    monitoring = true
    watch.pollSafety()
    finish()
    check(watch.safetyQueue?.events?.size == 4 && ackCount == 2 && submitted.isEmpty())
    check(alerts == listOf(Triple(epoch, 1L, true)))
    watch.pollSafety()
    finish()
    check(submitted.isEmpty() && locationReads == 0 && alerts.size == 1)
    // A visible composable is insufficient in the background. Resume the UI before sending.
    watch.pauseSafetyUi()
    foreground = true
    watch.pollSafety()
    finish()
    check(submitted.isEmpty() && locationReads == 0)
    watch.setSafetyScreenVisible(true)
    watch.pollSafety()
    finish()
    check(submitted.isEmpty() && locationReads == 1)
    watch.setSafetyScreenVisible(false)
    watch.pollSafety()
    finish()
    check(submitted.isEmpty() && locationReads == 1)
    watch.setSafetyScreenVisible(true)
    watch.pollSafety()
    finish()
    watch.pollSafety()
    finish()
    check(submitted == listOf(epoch to 1L) && locationReads == 2)
    watch.setSafetyScreenVisible(false)
    watch.setSafetyScreenVisible(true)
    watch.pollSafety()
    finish()
    check(submitted == listOf(epoch to 1L) && locationReads == 2)
    val active = checkNotNull(watch.safetyQueue).events.first()
    watch.confirmSafetyAction(epoch, active) { joined = true }
    finish()
    check(joined)
    watch.cancelSafety(epoch, active)
    finish()
    check(watch.safetyQueue?.events?.first()?.phase == 3 && cancelCount == 1)
    watch.pollSafety()
    finish()
    check(ackCount == 3 && watch.safetyQueue?.events?.first()?.acknowledged == true && submitted.size == 1)
    check(alerts == listOf(Triple(epoch, 1L, true), Triple(epoch, 1L, false)))
    watch.confirmSafetyAction(epoch, active) { error("A cancelled revision cannot launch an action") }
    finish()
    check(cancelCount == 1)
    // Same revision cannot lose a persisted acknowledgement on a delayed page.
    val replayed = mergeD3SafetyQueue(eventStore, D3SafetyQueue(epoch, eventList.map { it.copy(flags = it.flags and 13) }))
    check(replayed.events.first().acknowledged)
    eventList = listOf(initial.copy(id = 5, phase = 1, flags = 4))
    watch.pollSafety()
    finish()
    watch.close()
    epoch++
    eventList = emptyList()
    watch = watch()
    watch.refresh()
    finish()
    watch.pollSafety()
    finish()
    check(watch.safetyQueue?.previousUnresolved == true && watch.safetyQueue?.events?.isEmpty() == true && ackCount == 4)
    // Phone ACK and cancellation can use BLE while Android is still obtaining a location.
    eventList = listOf(initial.copy(id = 6))
    watch.setSafetyScreenVisible(true)
    val locating = CompletableDeferred<Unit>()
    pendingLocation = locating
    watch.pollSafety()
    withTimeout(1_000L) {
        locationStarted.await()
        while (watch.busy) yield()
    }
    val pending = checkNotNull(watch.safetyQueue).events.single()
    check(pending.acknowledged && watch.canInteract && !locating.isCompleted)
    watch.cancelSafety(epoch, pending)
    withTimeout(1_000L) { while (watch.busy) yield() }
    check(watch.safetyQueue?.events?.single()?.phase == 3)
    watch.pollSafety()
    finish()
    check(submitted.size == 1 && !locating.isCompleted)
    pendingLocation = null
    watch.setSafetyScreenVisible(false)
    eventList = listOf(initial.copy(id = 8))
    watch.pollSafety()
    finish()
    val readsBeforeCancel = locationReads
    eventList = listOf(initial.copy(id = 8, phase = 3, revision = 3, flags = 2))
    watch.pollSafety()
    finish()
    watch.setSafetyScreenVisible(true)
    watch.pollSafety()
    finish()
    check(submitted.size == 1 && locationReads == readsBeforeCancel)
    // Foreground resumption baselines old confirmed events even if they have no ACK yet.
    watch.pauseSafetyPolling()
    eventList = listOf(initial.copy(id = 9))
    watch.pollSafety()
    finish()
    check(submitted.size == 1)
    watch.queryOtaAvailability()
    finish()
    check(watch.ota == D3OtaAvailability(0, 1, 0))
    watch.close()
    watch = watch()
    watch.refresh()
    finish()
    var beforeManual = statusQueries
    letPollFinish = CompletableDeferred()
    watch.pollSafety()
    pollingStarted.await()
    check(watch.busy && watch.canInteract && watch.canSetTime && !watch.canRefresh)
    watch.refresh()
    watch.refresh()
    check(watch.waitingForInteraction && !watch.canInteract && statusQueries == beforeManual)
    checkNotNull(letPollFinish).complete(Unit)
    finish()
    finish()
    check(watch.canInteract && !watch.waitingForInteraction && statusQueries == beforeManual + 1)

    beforeManual = statusQueries
    pollingStarted = CompletableDeferred()
    letPollFinish = CompletableDeferred()
    watch.pollSafety()
    pollingStarted.await()
    watch.refresh()
    watch.close()
    checkNotNull(letPollFinish).complete(Unit)
    finish()
    check(!watch.canInteract && !watch.waitingForInteraction && statusQueries == beforeManual)
    letPollFinish = null
    serviceBits = 0
    watch = watch()
    watch.refresh()
    finish()
    watch.pollHealth()
    finish()
    watch.pollSafety()
    finish()
    check(watch.healthSupported == false && watch.safetySupported == false)
}
