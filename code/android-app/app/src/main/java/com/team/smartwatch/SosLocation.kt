package com.team.smartwatch

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.location.LocationManagerCompat
import androidx.core.os.CancellationSignal
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal fun sosLocationPermissions() = arrayOf(
    Manifest.permission.ACCESS_FINE_LOCATION,
    Manifest.permission.ACCESS_COARSE_LOCATION,
)

internal fun hasSosLocationPermission(context: Context): Boolean =
    sosLocationPermissions().any { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

internal fun isPhoneLocationEnabled(context: Context): Boolean =
    context.getSystemService(LocationManager::class.java)?.let(LocationManagerCompat::isLocationEnabled) == true

private fun hasPreciseLocationPermission(context: Context): Boolean =
    context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private suspend fun requestPosition(manager: LocationManager, provider: String): Location? =
    suspendCancellableCoroutine { continuation ->
        val cancellation = CancellationSignal()
        continuation.invokeOnCancellation { cancellation.cancel() }
        LocationManagerCompat.getCurrentLocation(manager, provider, cancellation, Executor { it.run() }) {
            if (continuation.isActive) continuation.resume(it)
        }
    }

private fun Location.isUsablePosition(maxAgeMillis: Long): Boolean {
    val ageMillis = SystemClock.elapsedRealtime() - elapsedRealtimeNanos / 1_000_000L
    return ageMillis in 0..maxAgeMillis && latitude in -90.0..90.0 && longitude in -180.0..180.0
}

private const val RECENT_POSITION_MS = 15_000L

private fun enabledPhoneLocationProviders(context: Context, manager: LocationManager): List<String> =
    buildList {
        add("fused")
        add(LocationManager.NETWORK_PROVIDER)
        if (hasPreciseLocationPermission(context)) add(LocationManager.GPS_PROVIDER)
    }.filter { it in manager.allProviders && manager.isProviderEnabled(it) }

private suspend fun firstUsablePosition(
    manager: LocationManager, providers: List<String>, timeoutMs: Long,
): Location? = withTimeoutOrNull(timeoutMs) {
    channelFlow {
        for (provider in providers) launch {
            val point = try {
                requestPosition(manager, provider)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
            if (point?.isUsablePosition(RECENT_POSITION_MS) == true) send(point)
        }
    }.firstOrNull()
}

@SuppressLint("MissingPermission")
private fun latestUsablePosition(
    manager: LocationManager, providers: List<String>, maxAgeMs: Long,
): Location? = providers.mapNotNull { provider ->
    try {
        manager.getLastKnownLocation(provider)?.takeIf { it.isUsablePosition(maxAgeMs) }
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}.maxByOrNull { it.elapsedRealtimeNanos }

// City weather can wait longer and fall back to a less recent point.
internal suspend fun readWeatherPhoneLocation(context: Context): Location? {
    if (!hasSosLocationPermission(context)) return null
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    if (!LocationManagerCompat.isLocationEnabled(manager)) return null
    val providers = enabledPhoneLocationProviders(context, manager)
    val live = firstUsablePosition(manager, providers, 10_000L)
    if (!hasSosLocationPermission(context) || !LocationManagerCompat.isLocationEnabled(manager)) return null
    return live ?: latestUsablePosition(manager, providers, 120_000L)
}

internal const val SOS_LOCATION_TIMEOUT_MS = 12_000L

internal data class SosLocationCheck(val message: String, val smsLine: String? = null)

internal suspend fun checkSosPhoneLocation(context: Context): SosLocationCheck {
    if (!hasSosLocationPermission(context)) return SosLocationCheck("App 尚未获得定位权限")
    val manager = context.getSystemService(LocationManager::class.java)
        ?: return SosLocationCheck("手机定位服务不可用")
    if (!LocationManagerCompat.isLocationEnabled(manager)) return SosLocationCheck("系统定位已关闭")
    val providers = enabledPhoneLocationProviders(context, manager)
    if (providers.isEmpty()) return SosLocationCheck("手机没有可用的定位来源")
    val location = latestUsablePosition(manager, providers, RECENT_POSITION_MS)
        ?: firstUsablePosition(manager, providers, SOS_LOCATION_TIMEOUT_MS)
    if (!hasSosLocationPermission(context)) return SosLocationCheck("App 尚未获得定位权限")
    if (!LocationManagerCompat.isLocationEnabled(manager)) return SosLocationCheck("系统定位已关闭")
    if (location?.isUsablePosition(RECENT_POSITION_MS) != true) {
        return SosLocationCheck("手机暂未返回有效位置")
    }
    val point = String.format(Locale.US, "%.5f,%.5f", location.longitude, location.latitude)
    val accuracy = if (location.hasAccuracy()) "（误差约 ${location.accuracy.roundToInt()} 米）" else ""
    return SosLocationCheck("已获取手机位置$accuracy", "求助时手机定位$accuracy：https://uri.amap.com/marker?position=$point&coordinate=wgs84")
}

internal suspend fun readSosLocation(context: Context): String? = checkSosPhoneLocation(context).smsLine
