package com.team.smartwatch

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.SmsManager
import org.json.JSONArray
import org.json.JSONObject

private const val RESULT_TIMEOUT_MS = 120_000L
internal const val SMS_SENT_ACTION = "com.team.smartwatch.SOS_SMS_SENT"

internal fun sosSmsResultLabel(parts: String, elapsedMs: Long): String = when {
    '2' in parts && '1' in parts -> "部分发送失败"
    '2' in parts -> "发送失败"
    parts.isNotEmpty() && parts.all { it == '1' } -> "已发送 · 送达待确认"
    elapsedMs >= RESULT_TIMEOUT_MS -> "发送结果未知"
    else -> "等待发送结果"
}

internal data class SosSmsRecipientResult(val name: String, val number: String, val status: String, val detail: String)

internal fun sosSmsPreferences(context: Context) =
    context.getSharedPreferences("live-sos-sms-attempts", Context.MODE_PRIVATE)

internal class SosSmsReceipts(context: Context) {
    private val prefs = sosSmsPreferences(context)
    private fun entry(key: String) = "result:$key"

    fun attempted(key: String): Boolean = prefs.getBoolean(key, false)

    fun begin(key: String, contacts: List<SosContact>, count: Int): Boolean = synchronized(lock) {
        if (attempted(key)) return false
        val data = JSONObject().put("time", System.currentTimeMillis()).put("people", JSONArray().apply {
            for (c in contacts) put(JSONObject().put("name", c.name).put("masked", c.maskedPhone)
                .put("parts", "0".repeat(count)))
        })
        prefs.edit().putBoolean(key, true).putString(entry(key), data.toString()).commit()
    }

    private fun read(key: String): JSONObject? = prefs.getString(entry(key), null)?.let {
        runCatching { JSONObject(it) }.getOrNull()
    }

    fun complete(key: String, index: Int, part: Int, sent: Boolean, detail: String = "") = synchronized(lock) {
        val data = read(key) ?: return@synchronized
        val person = data.getJSONArray("people").optJSONObject(index) ?: return@synchronized
        val parts = person.getString("parts").toCharArray()
        if (part == -1) {
            for (i in parts.indices) if (parts[i] == '0') parts[i] = '2'
        } else {
            if (part !in parts.indices || parts[part] != '0') return@synchronized
            parts[part] = if (sent) '1' else '2'
        }
        person.put("parts", parts.concatToString())
        if (!sent && detail.isNotEmpty()) person.put("detail", detail)
        prefs.edit().putString(entry(key), data.toString()).apply()
    }

    fun results(key: String, now: Long): List<SosSmsRecipientResult> {
        val data = read(key) ?: return emptyList()
        val people = data.getJSONArray("people")
        return List(people.length()) { i ->
            val person = people.getJSONObject(i)
            SosSmsRecipientResult(person.getString("name"), person.getString("masked"),
                sosSmsResultLabel(person.getString("parts"), now - data.getLong("time")), person.optString("detail"))
        }
    }

    companion object {
        private val lock = Any()
    }
}

internal fun sosSmsResultIntent(context: Context, key: String, recipient: Int, part: Int): PendingIntent {
    val intent = Intent(context, SosSmsSentReceiver::class.java).setAction(SMS_SENT_ACTION)
        .setData(Uri.Builder().scheme("smartwatch-sms").authority("sent").appendPath(key)
            .appendPath(recipient.toString()).appendPath(part.toString()).build())
    return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
}

class SosSmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SMS_SENT_ACTION) return
        val path = intent.data?.pathSegments ?: return
        if (path.size != 3) return
        val recipient = path[1].toIntOrNull() ?: return
        val part = path[2].toIntOrNull()?.takeIf { it >= 0 } ?: return
        val detail = when (resultCode) {
            Activity.RESULT_OK -> ""
            SmsManager.RESULT_ERROR_RADIO_OFF -> "移动网络已关闭"
            SmsManager.RESULT_ERROR_NO_SERVICE -> "手机暂无短信网络服务"
            SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "系统限制发送频率"
            else -> "系统错误 $resultCode"
        }
        SosSmsReceipts(context).complete(path[0], recipient, part, resultCode == Activity.RESULT_OK, detail)
    }
}
