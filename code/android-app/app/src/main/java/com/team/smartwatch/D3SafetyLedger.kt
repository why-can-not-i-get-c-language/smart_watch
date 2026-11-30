package com.team.smartwatch

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class D3SafetyQueue(
    val epoch: Long,
    val events: List<D3SafetyEvent>,
    val previousUnresolved: Boolean = false,
)

internal fun mergeD3SafetyQueue(previous: D3SafetyQueue?, current: D3SafetyQueue): D3SafetyQueue {
    val sameBoot = previous?.takeIf { it.epoch == current.epoch }
    val stored = sameBoot?.events.orEmpty().associateBy { it.id }
    val events = current.events.map { event ->
        val old = stored[event.id]
        when {
            old == null || event.revision > old.revision -> event
            event.revision < old.revision -> old
            old.acknowledged -> event.copy(flags = (event.flags or 2) and 7)
            else -> event
        }
    }
    val unresolved = previous?.let { it.previousUnresolved || sameBoot == null && it.events.any(D3SafetyEvent::active) } ?: false
    return D3SafetyQueue(current.epoch, events, unresolved)
}

internal class D3SafetyLedger(context: Context) {
    private val preferences = context.getSharedPreferences("watch-safety-events", Context.MODE_PRIVATE)

    suspend fun remember(uid: String, queue: D3SafetyQueue): D3SafetyQueue = withContext(Dispatchers.IO) {
        val stored = preferences.getString(uid, null)?.let { raw ->
            val data = JSONObject(raw)
            val events = data.getJSONArray("events")
            D3SafetyQueue(data.getLong("epoch"), List(events.length()) { index ->
                val event = events.getJSONObject(index)
                D3SafetyEvent(event.getLong("id"), event.getLong("revision"), event.optLong("utc", 0).takeIf { it != 0L },
                    event.getLong("updated"), event.getInt("source"), event.getInt("phase"), event.getInt("flags"))
            }, data.getBoolean("previousUnresolved"))
        }
        val merged = mergeD3SafetyQueue(stored, queue)
        if (merged != stored) {
            val events = JSONArray()
            for (event in merged.events) {
                events.put(JSONObject().put("id", event.id).put("revision", event.revision).put("utc", event.utc ?: 0L)
                    .put("updated", event.updatedMs).put("source", event.source).put("phase", event.phase).put("flags", event.flags))
            }
            val data = JSONObject().put("epoch", merged.epoch).put("events", events)
                .put("previousUnresolved", merged.previousUnresolved)
            check(preferences.edit().putString(uid, data.toString()).commit()) { "无法保存 SOS 接收记录" }
        }
        merged
    }
}
