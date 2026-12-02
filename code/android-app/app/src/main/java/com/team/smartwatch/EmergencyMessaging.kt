package com.team.smartwatch

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal const val SOS_CONTACT_LIMIT = 5
internal const val SOS_SMS_PRESET_LIMIT = 140
internal const val DEFAULT_SOS_SMS_PRESET = "【手表 SOS】我的手表发出了求助，请尽快联系我。"
internal const val SOS_SMS_PRESET_KEY = "sms-preset"

internal fun savedSosSmsPreset(preferences: SharedPreferences): String =
    preferences.getString(SOS_SMS_PRESET_KEY, null)?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_SOS_SMS_PRESET

internal fun formatSosSms(preset: String, location: String?): String =
    "${preset.trim().ifEmpty { DEFAULT_SOS_SMS_PRESET }}\n${location ?: "手机定位：未获取"}"

internal data class SosContact(val name: String = "", val phone: String = "") {
    val maskedPhone: String get() = phone.takeLast(4).padStart(phone.length, '*')
}

internal fun List<SosContact>.normalizedSosContacts(): List<SosContact> =
    map { SosContact(it.name.trim(), it.phone.trim()) }
        .filter { it.name.isNotEmpty() || it.phone.isNotEmpty() }

internal val builtInDemoContacts = listOf(
    SosContact("演示联系人甲", "00000000001"),
    SosContact("演示联系人乙", "00000000002"),
    SosContact("演示联系人丙", "00000000003"),
)

internal fun List<SosContact>.withoutDemoContacts() = filterNot { contact ->
    builtInDemoContacts.any { it.phone == contact.phone.trim().removePrefix("+") }
}

internal fun List<SosContact>.encodeContacts(): JSONArray = JSONArray().apply {
    for (contact in this@encodeContacts) {
        put(JSONObject().put("name", contact.name).put("phone", contact.phone))
    }
}

internal fun JSONArray.decodeContacts(): List<SosContact> = List(length()) { i ->
    val contact = getJSONObject(i)
    SosContact(contact.getString("name"), contact.getString("phone"))
}

internal enum class SmsDemoResult(val label: String) {
    SUCCESS("模拟发送成功"),
    FAILURE("模拟发送失败"),
    NO_PERMISSION("模拟短信权限被拒绝"),
    NO_SIM("模拟无可用 SIM 卡"),
    TIMEOUT("模拟发送结果未知"),
    WAIT_FOR_RESTART("模拟等待回执（重启检查）"),
}

internal enum class SmsStage { NOT_SENT, BLOCKED, SENDING, SENT, FAILED, UNKNOWN }

internal data class SosMessage(val contactName: String, val phone: String, val body: String)

// 只检查号码格式，不据此认定号码存在或可收到短信。
internal fun contactError(name: String, phone: String): String? = when {
    name.isBlank() || name.trim().length > 30 -> "联系人称呼需为 1–30 个字符"
    !Regex("^\\+?[0-9]{7,15}$").matches(phone.trim()) -> "号码需为 7–15 位数字，可用 + 开头"
    else -> null
}

internal fun sosPreferences(context: Context): SharedPreferences =
    context.getSharedPreferences("emergency-contact", Context.MODE_PRIVATE)

internal fun loadSosContacts(preferences: SharedPreferences, includeDemo: Boolean = false): List<SosContact> {
    val stored = preferences.getString("ordered-contacts", null)
    val contacts = if (stored != null) {
        runCatching { JSONArray(stored).decodeContacts() }.getOrDefault(emptyList())
    } else {
        listOf(SosContact(preferences.getString("name", "").orEmpty(), preferences.getString("phone", "").orEmpty()))
    }.filter { contactError(it.name, it.phone) == null }
    return if (includeDemo) contacts else contacts.withoutDemoContacts()
}
