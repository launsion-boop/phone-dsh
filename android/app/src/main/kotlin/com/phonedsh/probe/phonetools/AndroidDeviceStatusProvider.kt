// phone-dsh — :app / com.phonedsh.probe.phonetools: `info` and `device.status`.
// SPDX-License-Identifier: MIT

package com.phonedsh.probe.phonetools

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolPayload
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONObject

/** Measured Android device snapshot consumed by [AndroidDeviceStatusProvider]. */
internal data class DeviceStatusReading(
    val model: String,
    val manufacturer: String,
    val brand: String,
    val device: String,
    val sdkInt: Int,
    val release: String,
    val abis: List<String>,
    val densityDpi: Int,
    val density: Double,
    val widthPx: Int,
    val heightPx: Int,
    val batteryLevelPercent: Int?,
    val batteryState: String,
    val freeDiskBytes: Long?,
    val totalDiskBytes: Long?,
    val darkMode: Boolean,
    val thermalState: String,
    val lowPowerMode: Boolean,
    val totalMemoryBytes: Long?,
    val availableMemoryBytes: Long?,
    val lowMemory: Boolean?,
    val networkConnected: Boolean,
    val networkTransport: String,
    val processorCount: Int,
    val timeZoneId: String,
)

/** Injectable reader seam so JVM and Robolectric tests can verify status fields deterministically. */
internal fun interface DeviceStatusReader {
    fun read(): DeviceStatusReading
}

/** Provides `phone.info` and `phone.device.status`. */
internal class AndroidDeviceStatusProvider(
    private val reader: DeviceStatusReader,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    fun info(): PhoneToolPayload {
        val snapshot = reader.read()
        val display = JSONObject()
            .put("density_dpi", snapshot.densityDpi)
            .put("density", snapshot.density)
            .put("width_px", snapshot.widthPx)
            .put("height_px", snapshot.heightPx)
        val data = JSONObject()
            .put("model", snapshot.model)
            .put("manufacturer", snapshot.manufacturer)
            .put("brand", snapshot.brand)
            .put("device", snapshot.device)
            .put("systemName", "Android")
            .put("systemVersion", snapshot.release)
            .put("sdk", snapshot.sdkInt)
            .put("release", snapshot.release)
            .put("abis", JSONArray(snapshot.abis))
            .put("display", display)
        return PhoneToolPayload(data = data)
    }

    fun deviceStatus(): PhoneToolPayload {
        val snapshot = reader.read()
        val battery = JSONObject()
            .put("levelPercent", snapshot.batteryLevelPercent ?: JSONObject.NULL)
            .put("state", snapshot.batteryState)
        val memoryTier = classifyMemoryTier(snapshot.totalMemoryBytes)
        val memory = JSONObject()
            .put("totalBytes", snapshot.totalMemoryBytes ?: JSONObject.NULL)
            .put("availableBytes", snapshot.availableMemoryBytes ?: JSONObject.NULL)
            .put("lowMemory", snapshot.lowMemory ?: JSONObject.NULL)
            .put("tier", memoryTier)
        val network = JSONObject()
            .put("connected", snapshot.networkConnected)
            .put("transport", snapshot.networkTransport)
        val data = JSONObject()
            .put("model", snapshot.model)
            .put("manufacturer", snapshot.manufacturer)
            .put("systemName", "Android")
            .put("systemVersion", snapshot.release)
            .put("sdk", snapshot.sdkInt)
            .put("battery", battery)
            .put("freeDisk", snapshot.freeDiskBytes ?: JSONObject.NULL)
            .put("totalDisk", snapshot.totalDiskBytes ?: JSONObject.NULL)
            .put("darkMode", snapshot.darkMode)
            .put("thermal", snapshot.thermalState)
            .put("lowPower", snapshot.lowPowerMode)
            .put("memory", memory)
            .put("memoryTier", memoryTier)
            .put("network", network)
            .put("processorCount", snapshot.processorCount)
            .put("timeZone", snapshot.timeZoneId)
            .put("at", PhoneToolEnvelope.iso8601(nowMillis()))
        return PhoneToolPayload(data = data)
    }

    companion object {
        private const val GIB: Long = 1024L * 1024L * 1024L

        fun classifyMemoryTier(totalMemoryBytes: Long?): String = when {
            totalMemoryBytes == null || totalMemoryBytes <= 0L -> "unknown"
            totalMemoryBytes < 4L * GIB -> "low"
            totalMemoryBytes < 8L * GIB -> "medium"
            else -> "high"
        }

        fun create(
            context: Context,
            nowMillis: () -> Long = System::currentTimeMillis,
        ): AndroidDeviceStatusProvider {
            val appContext = context.applicationContext ?: context
            return AndroidDeviceStatusProvider(
                reader = DeviceStatusReader { readFromAndroid(appContext) },
                nowMillis = nowMillis,
            )
        }

        private fun readFromAndroid(context: Context): DeviceStatusReading {
            val metrics = context.resources.displayMetrics
            val battery = readBattery(context)
            val disk = readDisk(context)
            val darkMode = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val thermal = readThermal(powerManager)
            val lowPower = runCatching { powerManager?.isPowerSaveMode == true }.getOrDefault(false)
            val memInfo = readMemory(context)
            val (connected, transport) = readNetwork(context)

            return DeviceStatusReading(
                model = Build.MODEL.orEmpty(),
                manufacturer = Build.MANUFACTURER.orEmpty(),
                brand = Build.BRAND.orEmpty(),
                device = Build.DEVICE.orEmpty(),
                sdkInt = Build.VERSION.SDK_INT,
                release = Build.VERSION.RELEASE.orEmpty(),
                abis = Build.SUPPORTED_ABIS?.toList().orEmpty(),
                densityDpi = metrics.densityDpi,
                density = metrics.density.toDouble(),
                widthPx = metrics.widthPixels,
                heightPx = metrics.heightPixels,
                batteryLevelPercent = battery.first,
                batteryState = battery.second,
                freeDiskBytes = disk.first,
                totalDiskBytes = disk.second,
                darkMode = darkMode,
                thermalState = thermal,
                lowPowerMode = lowPower,
                totalMemoryBytes = memInfo?.totalMem?.takeIf { it > 0L },
                availableMemoryBytes = memInfo?.availMem?.takeIf { it >= 0L },
                lowMemory = memInfo?.lowMemory,
                networkConnected = connected,
                networkTransport = transport,
                processorCount = Runtime.getRuntime().availableProcessors(),
                timeZoneId = TimeZone.getDefault().id,
            )
        }

        private fun readBattery(context: Context): Pair<Int?, String> {
            val intent: Intent? = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val intentPercent = if (level >= 0 && scale > 0) {
                ((level * 100.0) / scale.toDouble()).toInt().coerceIn(0, 100)
            } else {
                null
            }
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val bmPercent = runCatching {
                bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            }.getOrNull()?.takeIf { it in 0..100 }
            val percent = intentPercent ?: bmPercent

            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN)
                ?: BatteryManager.BATTERY_STATUS_UNKNOWN
            val state = when (status) {
                BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
                BatteryManager.BATTERY_STATUS_FULL -> "full"
                BatteryManager.BATTERY_STATUS_DISCHARGING -> "unplugged"
                BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
                else -> "unknown"
            }
            return percent to state
        }

        private fun readDisk(context: Context): Pair<Long?, Long?> = runCatching {
            val stat = StatFs(context.filesDir.path)
            stat.availableBytes to stat.totalBytes
        }.getOrElse { null to null }

        private fun readThermal(powerManager: PowerManager?): String {
            if (powerManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                return "unknown"
            }
            return runCatching {
                when (powerManager.currentThermalStatus) {
                    PowerManager.THERMAL_STATUS_NONE -> "nominal"
                    PowerManager.THERMAL_STATUS_LIGHT -> "fair"
                    PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
                    PowerManager.THERMAL_STATUS_SEVERE -> "serious"
                    PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
                    PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
                    PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
                    else -> "unknown"
                }
            }.getOrDefault("unknown")
        }

        private fun readMemory(context: Context): ActivityManager.MemoryInfo? = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return null
            ActivityManager.MemoryInfo().also(am::getMemoryInfo)
        }.getOrNull()

        private fun readNetwork(context: Context): Pair<Boolean, String> = runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false to "none"
            val network = cm.activeNetwork ?: return false to "none"
            val caps = cm.getNetworkCapabilities(network) ?: return false to "none"
            val transport = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> "other"
            }
            true to transport
        }.getOrElse { false to "unknown" }
    }
}
