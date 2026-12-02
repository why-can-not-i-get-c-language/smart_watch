package com.team.smartwatch

import android.content.Context
import org.json.JSONObject

internal const val HEALTH_HOUR_MS = 3_600_000L
internal const val HEALTH_HISTORY_HOURS = 24

internal fun healthHours(now: Long): LongRange {
    val latest = now / HEALTH_HOUR_MS
    return (latest - HEALTH_HISTORY_HOURS + 1)..latest
}

internal data class LiveHealthHour(val hour: Long, val heart: Long?, val oxygen: Long?)

internal class HealthTrendStore(context: Context) {
    private val preferences = context.getSharedPreferences("watch-health-hours", Context.MODE_PRIVATE)

    fun lastDevice(): String? = preferences.getString("latest-device", null)

    fun record(device: String, time: Long, heart: Long?, oxygen: Long?) {
        if (heart == null && oxygen == null) return
        val key = "health:$device"
        val bucket = time / HEALTH_HOUR_MS
        val retained = healthHours(System.currentTimeMillis())
        if (bucket !in retained) return
        val data = load(device)
        val old = data.optJSONObject(bucket.toString())
        if ((heart == null || old?.has("heart") == true) && (oxygen == null || old?.has("oxygen") == true)) return
        val entry = old ?: JSONObject().also { data.put(bucket.toString(), it) }
        if (heart != null && !entry.has("heart")) entry.put("heart", heart)
        if (oxygen != null && !entry.has("oxygen")) entry.put("oxygen", oxygen)
        data.keys().asSequence().toList().filter { it.toLongOrNull()?.let(retained::contains) != true }.forEach(data::remove)
        preferences.edit().putString(key, data.toString()).putString("latest-device", device).apply()
    }

    fun read(device: String?, now: Long): List<LiveHealthHour> {
        val data = device?.let(::load)
        return healthHours(now).map { h ->
            val entry = data?.optJSONObject(h.toString())
            LiveHealthHour(h, entry?.optLong("heart")?.takeIf { it > 0 },
                entry?.optLong("oxygen")?.takeIf { it > 0 })
        }
    }

    private fun load(device: String): JSONObject = preferences.getString("health:$device", null)?.let {
        runCatching { JSONObject(it) }.getOrNull()
    } ?: JSONObject()
}
