package com.team.smartwatch

import java.io.StringWriter
import java.util.zip.CRC32
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class PhoneFeaturesTest {
    @Test
    fun dailyAlarmPortRequiresIndependentReadback() = runBlocking {
        val changed = DailyWatchAlarm(true, 6, 5)
        var accepted = DailyWatchAlarm(false, 7, 0)
        var reads = 0
        val fake = object : WatchOptionalPorts {
            override fun supportsDailyAlarm(services: D3Services) = true
            override suspend fun readDailyAlarm(): DailyWatchAlarm {
                reads++
                return accepted
            }
            override suspend fun writeDailyAlarm(value: DailyWatchAlarm) {
                if (value.enabled) accepted = value
            }
        }
        assertEquals("06:05", changed.timeLabel)
        assertEquals(changed, fake.writeVerifiedAlarm(changed))
        assertTrue(runCatching { fake.writeVerifiedAlarm(changed.copy(enabled = false)) }.isFailure)
        assertEquals(2, reads)
    }

    @Test
    fun multipartSmsReceiptsDistinguishSentFailedAndMissingCallbacks() {
        assertEquals("等待发送结果", sosSmsResultLabel("100", 10_000))
        assertEquals("部分发送失败", sosSmsResultLabel("102", 10_000))
        assertEquals("发送失败", sosSmsResultLabel("20", 10_000))
        assertEquals("已发送 · 送达待确认", sosSmsResultLabel("111", 200_000))
        assertEquals("发送结果未知", sosSmsResultLabel("110", 120_000))
    }

    @Test
    fun healthRecordsShowBeijingWholeHoursAcrossMidnight() {
        assertEquals(listOf("23:00", "00:00", "01:00"), (15L..17L).map(::healthHourLabel))
        val labels = healthHours(40L * HEALTH_HOUR_MS).map(::healthHourLabel)
        assertEquals(24, labels.distinct().size)
        assertTrue(labels.all { it.matches(Regex("[0-2][0-9]:00")) })
    }

    @Test
    fun healthHistoryHasExactlyTwentyFourLocalHourSlots() {
        assertEquals(24, healthHours(1_795_795_200_000L).count())
        assertEquals(healthHours(1_795_795_200_000L).last + 1, healthHours(1_795_798_800_000L).last)
    }

    private fun testOtaImage(): ByteArray {
        val image = ByteArray(104).apply {
            putLittleEndian(0, 0x20002000, 4)
            putLittleEndian(4, OTA_TARGET + 9, 4)
        }
        val header = ByteArray(OTA_HEADER).apply {
            "SWOTA001".toByteArray().copyInto(this)
            putLittleEndian(8, 1, 2)
            putLittleEndian(10, OTA_HEADER.toLong(), 2)
            putLittleEndian(12, 1, 2)
            putLittleEndian(16, OTA_TARGET, 4)
            putLittleEndian(20, image.size.toLong(), 4)
            putLittleEndian(24, CRC32().apply { update(image) }.value, 4)
            putLittleEndian(28, 2026120202, 4)
            "TEST-02".toByteArray().copyInto(this, 36)
            this[32] = 7
            val headBytes = copyOfRange(0, 60)
            putLittleEndian(60, CRC32().apply { update(headBytes) }.value, 4)
        }
        return header + image
    }

    @Test
    fun otaReaderRejectsTruncatedOrCorruptedImages() {
        val source = testOtaImage()
        val decoded = readOtaFile(source.inputStream())
        assertEquals(104, decoded.header.size)
        assertEquals("TEST-02", decoded.header.firmware)
        assertThrows(IllegalArgumentException::class.java) { readOtaFile(source.dropLast(1).toByteArray().inputStream()) }
        assertThrows(IllegalArgumentException::class.java) {
            readOtaFile(source.copyOf().apply { this[OTA_HEADER + 10] = 1 }.inputStream())
        }
    }

    @Test
    fun otaTransferResumesFromConfirmedOffsetAndNeverInstalls() = runBlocking {
        val file = readOtaFile(testOtaImage().inputStream())
        val device = D3Identity("watch", "TEST-01", 1, 0, 0)
        val asked = mutableListOf<D3Command>()
        val remote = D3OtaAvailability(3, 0, OTA_RECEIVE or OTA_VERIFY or OTA_LINK_RESUME,
            hardware = 1, target = OTA_TARGET, maxImage = OTA_MAX_IMAGE.toLong(), maxChunk = 96,
            headerBytes = OTA_HEADER, confirmed = 96, manifest = file.header, activeBase = OTA_TARGET)
        val handler: suspend (D3Command, ByteArray) -> D3OtaAvailability = { command, payload ->
            asked += command
            when (command) {
                D3Command.OTA_QUERY -> remote
                D3Command.OTA_CHUNK -> {
                    assertEquals(96L, payload.u32(8))
                    assertEquals(8L, payload.littleEndian(2, 2))
                    remote.copy(confirmed = 104)
                }
                D3Command.OTA_FINISH -> {
                    assertEquals(0, payload.u8(1))
                    remote.copy(state = 5, confirmed = 104)
                }
                else -> error("Unexpected OTA command")
            }
        }
        val transfer = D3OtaTransfer(handler)
        assertEquals(5, transfer.transfer(file, device, sameBoot = true).state)
        assertEquals(listOf(D3Command.OTA_QUERY, D3Command.OTA_CHUNK, D3Command.OTA_FINISH), asked)
        asked.clear()
        assertTrue(runCatching { transfer.transfer(file, device, sameBoot = false) }.isFailure)
        assertEquals(listOf(D3Command.OTA_QUERY), asked)
    }

    @Test
    fun sosSmsUsesTheSavedBodyAndOnlyAppendsAvailablePhoneLocation() {
        val link = "求助时手机定位：https://uri.amap.com/marker?position=120.00000,30.00000&coordinate=wgs84"
        assertEquals("请来帮我。\n请回短信。\n$link", formatSosSms("  请来帮我。\n请回短信。  ", link))
        assertEquals("${DEFAULT_SOS_SMS_PRESET}\n手机定位：未获取", formatSosSms("  ", null))
    }
    @Test
    fun reopeningBlankContactEditorDoesNotCreateAChange() {
        assertEquals(emptyList<SosContact>(), listOf(SosContact(" ", "")).normalizedSosContacts())
        val saved = SosContact("联系人", "12025550100")
        assertEquals(listOf(saved), listOf(SosContact(" 联系人 ", "12025550100 "), SosContact()).normalizedSosContacts())
        assertEquals(listOf(SosContact("", "12025550100")),
            listOf(SosContact("", "12025550100")).normalizedSosContacts())
    }

    @Test
    fun liveContactsKeepUserEntriesAndSkipPreviousDemoNumbers() {
        val first = SosContact("联系人一", "+12025550100")
        val second = SosContact("联系人二", "+12025550101")
        val old = listOf(builtInDemoContacts[1].copy(name = "测试"), first, builtInDemoContacts[0], second)
        assertEquals(listOf(first, second), old.withoutDemoContacts())
    }

    @Test
    fun realD3SnapshotExpiresAndExportsStatusWithoutInventingValues() {
        val missing = D3Reading(D3DataState.UNSUPPORTED, null, null)
        val zeroSteps = D3Reading(D3DataState.VALID, 0, 250)
        val data = D3Status(80, missing, zeroSteps, 0, missing, missing, missing, missing)
        val snapshot = D3Snapshot(data, 1_795_795_200_000L, 12_000L)
        assertTrue(snapshot.isFresh(57_000L))
        assertFalse(snapshot.isFresh(57_001L))
        val csv = liveSnapshotCsv(snapshot)
        assertTrue(csv.contains(",session_steps,0,steps,valid,250"))
        assertTrue(csv.contains(",oxygen_estimate,,0.01 percent,unsupported,"))
    }

    @Test
    fun demoHistoryPagesExportZeroAndMissingReadingsSeparately() = runBlocking {
        val source = demoHistory(Reading.Valid(DailySteps(4260, SimulatedWatch.DEMO_DATE), "09:30"))
        val repository = WatchRepository(OfflineWatchSession(source))
        val query = HistoryQuery(HistoryKind.DAILY_PARTIAL_STEPS, limit = 5)
        val first = repository.history(query)
        val second = repository.history(query.copy(cursor = checkNotNull(first.nextCursor)))
        val records = first.records + second.records
        val daily = latestDailyStepRecords(records.reversed())
        assertEquals(8, records.map { it.id }.distinct().size)
        assertEquals(7, daily.size)
        assertEquals(4260, (daily.first().value as Reading.Valid).value)
        assertFalse(daily.any { it.id == "99" })
        assertNull(second.nextCursor)
        val csv = StringWriter().also { exportHistoryCsv(daily, it) }.toString()
        assertTrue(csv.contains("DAILY_PARTIAL_STEPS"))
        assertTrue(csv.contains("\"0\",\"steps\",\"valid\",\"valid\""))
        assertTrue(csv.contains("\"\",\"steps\",\"valid\",\"missing\""))
        assertEquals(13, source.count { it.kind == HistoryKind.HEART_RATE })
        assertEquals(13, source.count { it.kind == HistoryKind.OXYGEN_ESTIMATE })
    }

    @Test
    fun reminderSettingsUseFirmwareValuesAndKeepOtherFields() = runBlocking {
        val device = OfflineWatchSession()
        val repository = WatchRepository(device)
        assertEquals(300, repository.saveReminderDelay(300))
        val low = repository.saveLowActivity(false, 5)
        assertEquals(300, low.reminderDelaySeconds)
        assertFalse(low.lowActivityEnabled)
        assertEquals(120, repository.saveLowActivity(true, 120).lowActivityMinutes)
        assertEquals(WatchError.INVALID_DATA,
            runCatching { repository.saveReminderDelay(31) }.exceptionOrNull().let { (it as WatchRequestException).reason })
        assertEquals(WatchError.INVALID_DATA,
            runCatching { repository.saveLowActivity(true, 4) }.exceptionOrNull().let { (it as WatchRequestException).reason })
        assertEquals(300, repository.getSettings().reminderDelaySeconds)
        assertEquals(120, repository.getSettings().lowActivityMinutes)
        device.mismatchSettings = true
        assertEquals(WatchError.READBACK_MISMATCH,
            runCatching { repository.saveReminderDelay(30) }.exceptionOrNull().let { (it as WatchRequestException).reason })
    }

    @Test
    fun forecastDateChangesAtShanghaiMidnight() {
        val midnightBeijing = 1795795200000L
        assertEquals(beijingDay(midnightBeijing / 1000) - 1, beijingDay(midnightBeijing / 1000 - 1))
        assertEquals("2026-11-27", forecastDate(midnightBeijing - 1))
        assertEquals("2026-11-28", forecastDate(midnightBeijing))
    }

    @Test
    fun weatherUsesCityPrecisionAndLocatedTimeZone() {
        assertEquals(30.3, cityWeatherCoordinate(30.2741), 0.00001)
        assertEquals(-118.2, cityWeatherCoordinate(-118.2437), 0.00001)
        val utcMorning = 1795748400000L
        assertEquals("2026-11-26", forecastDate(utcMorning, "America/Los_Angeles"))
        assertEquals("2026-11-27", forecastDate(utcMorning, "Asia/Shanghai"))
    }

    @Test
    fun currentWeatherAcceptsNegativeTemperatureAndZeroHumidity() {
        val observedAt = weatherObservationTime("2026-11-27T00:00", "Asia/Shanghai")
        assertEquals(1795708800000L, observedAt)
        val current = checkNotNull(currentWeather(2, -3.2, 0.0, observedAt))
        assertEquals(-3.2, current.temperature, 0.0)
        assertEquals(0, current.humidityPercent)
        assertTrue(current.isFresh(observedAt + 3_599_999L))
        assertFalse(current.isFresh(observedAt + 3_600_000L))
        assertFalse(current.isFresh(observedAt - 1L))
    }

    @Test
    fun invalidCurrentWeatherCannotBeDisplayedAsAReading() {
        assertNull(currentWeather(2, 20.0, 101.0, 1L))
        assertNull(currentWeather(2, 20.0, Double.NaN, 1L))
        assertNull(currentWeather(2, Double.NaN, 68.0, 1L))
        assertNull(currentWeather(-1, 20.0, 68.0, 1L))
        assertEquals(0L, weatherObservationTime("2026-11-31T07:15", "Asia/Shanghai"))
        assertEquals(0L, weatherObservationTime("2026-11-27T07:15x", "Asia/Shanghai"))
    }

    @Test
    fun weatherLocationShowsCityAndDistrictWhenAvailable() {
        assertEquals(WeatherArea("杭州市", "西湖区"), resolveWeatherArea("杭州市", "西湖区", null, "浙江省"))
        assertEquals(WeatherArea("北京市", "朝阳区"), resolveWeatherArea("朝阳区", null, "市辖区", "北京市"))
        assertEquals(WeatherArea("杭州市", "淳安县"), resolveWeatherArea(null, "淳安县", "杭州市", "浙江省"))
    }

    @Test
    fun weatherLocationOmitsStreetNamesAndUnavailableDistricts() {
        assertEquals(WeatherArea("杭州市", null), resolveWeatherArea(" 杭州市 ", "翠苑街道", "市辖区", "浙江省"))
        assertEquals(WeatherArea("香港特别行政区", null), resolveWeatherArea(null, null, null, "香港特别行政区"))
        assertNull(resolveWeatherArea(null, null, "市辖区", "浙江省"))
    }

    @Test
    fun setWeatherUsesOfficialFieldsAndRemainingTtl() {
        val observed = 1_795_754_700_000L
        assertEquals(12, D3Command.SET_WEATHER.wire)
        assertFalse(D3Services(0x1ff, 7).supports(D3Command.SET_WEATHER))
        assertTrue(D3Services(0x3ff, 7).supports(D3Command.SET_WEATHER))
        val reading = CurrentWeather(2, -3.2, 68, observed)
        val weather = checkNotNull(reading.toWatchWeather(observed + 61_000L))
        val expected = byteArrayOf(1, 1, 0xe0.toByte(), 0xff.toByte(), 58, 0, 0, 0)
        assertEquals(WatchWeather(WatchWeatherCondition.PARTLY_CLEAR, -32, 58), weather)
        assertArrayEquals(expected, weather.encodeWeather())
        assertEquals(weather, decodeWeather(expected))
        assertNull(reading.toWatchWeather(observed + CURRENT_WEATHER_MAX_AGE_MS - 59_999L))
        assertNull(reading.copy(temperature = 60.01).toWatchWeather(observed))
        assertEquals(WatchWeatherCondition.OTHER, reading.copy(weatherCode = -1).toWatchWeather(observed)?.condition)
        assertEquals(WatchWeatherCondition.THUNDER, WatchWeatherCondition.fromWeatherCode(99))
    }

    @Test
    fun weatherRetriesTheIdenticalFrameWhenAckIsMissing() = runBlocking {
        val writes = mutableListOf<ByteArray>()
        lateinit var client: D3Client
        client = D3Client(write = { raw ->
            D3FrameReader().feed(raw, 0) { request ->
                if (request.command == D3Command.INFO.wire) {
                    client.receive(request.copy(response = true, payload = byteArrayOf(0)).encode())
                } else {
                    writes += raw
                    if (writes.size == 2) client.receive(request.copy(response = true, payload = byteArrayOf(0)).encode())
                }
            }
            true
        }, clock = { D3Timestamp(1, 1_795_754_700_000L) }, responseTimeoutMs = 10L)
        client.newSession()
        client.request(D3Command.INFO)
        val payload = WatchWeather(WatchWeatherCondition.RAIN, -10, 20).encodeWeather()
        checkWeatherReply(client.request(D3Command.SET_WEATHER, attempts = 2) { payload }.payload)
        assertEquals(2, writes.size)
        assertArrayEquals(writes[0], writes[1])
    }

    @Test
    fun weatherRejectsMalformedFieldsAndRequiresStatusOnlyAck() {
        val valid = WatchWeather(WatchWeatherCondition.CLEAR, 200, 30).encodeWeather()
        assertThrows(IllegalArgumentException::class.java) { decodeWeather(valid.copyOf(7)) }
        for ((offset, value) in listOf(0 to 2, 1 to 9, 4 to 0, 6 to 1)) {
            assertThrows(IllegalArgumentException::class.java) {
                decodeWeather(valid.copyOf().apply { this[offset] = value.toByte() })
            }
        }
        checkWeatherReply(byteArrayOf(0))
        assertThrows(IllegalArgumentException::class.java) { checkWeatherReply(byteArrayOf(0, 0)) }
        assertThrows(D3DeviceError::class.java) { checkWeatherReply(byteArrayOf(3)) }
    }

    @Test
    fun reminderChangesPreserveTheOtherSettingAndRequireReadback() = runBlocking {
        val device = OfflineWatchSession()
        val repository = WatchRepository(device)
        val before = repository.getSettings()
        val alarm = repository.saveAlarm(false, 6, 45)
        assertEquals(before.copy(alarmEnabled = false, alarmHour = 6, alarmMinute = 45), alarm)
        val lowActivity = repository.saveLowActivity(false, 90)
        assertEquals(alarm.copy(lowActivityEnabled = false, lowActivityMinutes = 90), lowActivity)
        assertEquals(lowActivity, repository.getSettings())
        device.mismatchSettings = true
        val result = runCatching { repository.saveLowActivity(true, 30) }
        assertEquals(WatchError.READBACK_MISMATCH, (result.exceptionOrNull() as? WatchRequestException)?.reason)
        val invalid = runCatching { repository.saveAlarm(true, 25, 0) }
        assertEquals(WatchError.INVALID_DATA, (invalid.exceptionOrNull() as? WatchRequestException)?.reason)
    }

    @Test
    fun historyRejectsWrongKindsOversizePagesAndRepeatedCursors() = runBlocking {
        val record = WatchRecord("step-1", HistoryKind.STEPS, Reading.Missing, Reading.Valid(0, ""))
        val request = HistoryQuery(HistoryKind.STEPS, limit = 1, cursor = "prior")
        val malformed = listOf(
            HistoryPage(listOf(record.copy(kind = HistoryKind.HEART_RATE)), null),
            HistoryPage(listOf(record, record.copy(id = "step-2")), null),
            HistoryPage(listOf(record), request.cursor),
        )
        for (page in malformed) {
            val watch = object : WatchSession by OfflineWatchSession() {
                override suspend fun getHistory(query: HistoryQuery) = page
            }
            val result = runCatching { WatchRepository(watch).history(request) }
            assertEquals(WatchError.INVALID_DATA, (result.exceptionOrNull() as? WatchRequestException)?.reason)
        }
    }
}
