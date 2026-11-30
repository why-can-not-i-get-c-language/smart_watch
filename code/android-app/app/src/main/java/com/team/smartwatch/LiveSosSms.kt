package com.team.smartwatch

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import kotlinx.coroutines.CancellationException

internal const val LIVE_SOS_SMS_ACTIVATION = "live-sos-sms-activation"

internal fun liveSosSmsActivation(preferences: SharedPreferences): Long =
    preferences.getLong(LIVE_SOS_SMS_ACTIVATION, 0L)

internal fun hasSosSmsPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED

internal suspend fun liveSosSmsBody(context: Context): String {
    val preset = savedSosSmsPreset(sosPreferences(context))
    val location = try {
        readSosLocation(context)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        null
    }
    return formatSosSms(preset, location)
}

/** Existing confirmed events are a baseline when the foreground session or opt-in changes. */
internal class LiveSosSmsGate {
    private var activation = 0L
    private var epoch: Long? = null
    private val resolved = mutableSetOf<Long>()

    fun observe(nextActivation: Long, queue: D3SafetyQueue): List<D3SafetyEvent> {
        val baseline = nextActivation != activation || queue.epoch != epoch
        if (baseline) resolved.clear()
        activation = nextActivation
        epoch = queue.epoch
        return queue.events.filter { event ->
            event.phase != 1 && resolved.add(event.id) && !baseline &&
                activation != 0L && event.phase == 2 && event.active && !event.acknowledged
        }
    }

    fun reset() {
        epoch = null
        resolved.clear()
    }
}

internal interface LiveSosSms {
    fun activation(): Long
    suspend fun body(): String
    fun submit(expectedActivation: Long, uid: String, epoch: Long, eventId: Long, body: String): String
}

internal class PhoneSosSms(private val context: Context) : LiveSosSms {
    private val preferences = sosPreferences(context)
    private val attempts = context.getSharedPreferences("live-sos-sms-attempts", Context.MODE_PRIVATE)

    override fun activation(): Long = if (BuildConfig.D3_FAULT_INJECTION) 0L else liveSosSmsActivation(preferences)

    override suspend fun body(): String = liveSosSmsBody(context)

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    override fun submit(expectedActivation: Long, uid: String, epoch: Long, eventId: Long, body: String): String {
        if (expectedActivation == 0L || expectedActivation != activation()) return "自动发送已关闭或设置已变化"
        if (!hasSosSmsPermission(context)) return "缺少短信权限，请手动发送"
        val feature = if (Build.VERSION.SDK_INT >= 33) PackageManager.FEATURE_TELEPHONY_MESSAGING
            else PackageManager.FEATURE_TELEPHONY
        if (!context.packageManager.hasSystemFeature(feature)) return "手机不支持短信服务，请检查设备"
        val subscription = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (subscription < 0) return "请在系统中设置可用的默认短信 SIM 卡，或手动发送"
        val contacts = loadSosContacts(preferences).distinctBy { it.phone.trim().removePrefix("+") }
        if (contacts.isEmpty()) return "没有可用紧急联系人，请先保存号码"
        val manager = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(subscription)
        } else SmsManager.getSmsManagerForSubscriptionId(subscription)
        if (manager == null) return "手机短信服务不可用，请手动发送"
        val parts = manager.divideMessage(body)
        if (parts.isEmpty()) return "无法生成求助短信，请手动发送"

        val key = "$uid:$epoch:$eventId"
        synchronized(attemptLock) {
            if (attempts.contains(key)) return "本事件已有提交记录，请先核对短信状态"
            if (!attempts.edit().putBoolean(key, true).commit()) return "求助提交记录保存失败，请手动发送"
        }

        var submitted = 0
        for (contact in contacts) {
            try {
                val phone = contact.phone.trim()
                if (parts.size == 1) manager.sendTextMessage(phone, null, body, null, null)
                else manager.sendMultipartTextMessage(phone, null, parts, null, null)
                submitted++
            } catch (_: RuntimeException) {
                // Calls that returned normally were queued locally. No automatic retry after a partial batch.
            }
        }
        return if (submitted == 0) "系统未接受本批短信，请检查权限和 SIM 卡"
            else "$submitted/${contacts.size} 位已提交给系统，发送及送达待确认"
    }

    private companion object {
        val attemptLock = Any()
    }
}
