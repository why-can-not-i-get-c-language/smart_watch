package com.team.smartwatch

import kotlin.math.roundToInt

internal enum class WatchWeatherCondition(val wire: Int) {
    CLEAR(0), PARTLY_CLEAR(1), OVERCAST(2), RAIN(3), SNOW(4), FOG(5), THUNDER(6), WIND(7), OTHER(8);

    companion object {
        fun fromWeatherCode(code: Int): WatchWeatherCondition = when (code) {
            0, 1 -> CLEAR
            2 -> PARTLY_CLEAR
            3 -> OVERCAST
            45, 48 -> FOG
            51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82 -> RAIN
            71, 73, 75, 77, 85, 86 -> SNOW
            95, 96, 99 -> THUNDER
            else -> OTHER
        }
    }
}

internal data class WatchWeather(
    val condition: WatchWeatherCondition,
    val temperatureTenths: Int,
    val ttlMinutes: Int,
) {
    init { require(temperatureTenths in -500..600 && ttlMinutes in 1..360) }
}

internal const val CURRENT_WEATHER_MAX_AGE_MS = 60 * 60 * 1_000L

internal fun CurrentWeather.toWatchWeather(nowMillis: Long): WatchWeather? {
    if (!isFresh(nowMillis) || !temperature.isFinite() || temperature !in -50.0..60.0) return null
    val ttl = ((CURRENT_WEATHER_MAX_AGE_MS - (nowMillis - observedAt)) / 60_000L).toInt()
    if (ttl < 1) return null
    return WatchWeather(WatchWeatherCondition.fromWeatherCode(weatherCode), (temperature * 10).roundToInt(), ttl)
}

internal fun WatchWeather.encodeWeather(): ByteArray = ByteArray(8).apply {
    this[0] = 1
    this[1] = condition.wire.toByte()
    putLittleEndian(2, temperatureTenths.toLong() and 0xffffL, 2)
    putLittleEndian(4, ttlMinutes.toLong(), 2)
}

internal fun decodeWeather(bytes: ByteArray): WatchWeather {
    require(bytes.size == 8 && bytes.u8(0) == 1 && bytes.littleEndian(6, 2) == 0L)
    val condition = requireNotNull(WatchWeatherCondition.entries.find { it.wire == bytes.u8(1) })
    return WatchWeather(condition, bytes.littleEndian(2, 2).toShort().toInt(), bytes.littleEndian(4, 2).toInt())
}

internal fun checkWeatherReply(payload: ByteArray) {
    payload.checkReply()
    require(payload.size == 1) { "天气回执格式异常" }
}
