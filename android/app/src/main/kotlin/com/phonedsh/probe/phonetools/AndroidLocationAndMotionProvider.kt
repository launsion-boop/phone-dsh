// phone-dsh — :app / com.phonedsh.probe.phonetools: location.current and motion.steps.
// SPDX-License-Identifier: MIT

package com.phonedsh.probe.phonetools

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolError
import com.phonedsh.dsh.host.PhoneToolException
import com.phonedsh.dsh.host.PhoneToolPayload
import com.phonedsh.ui.page.PhoneCapability
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

/** Single-shot location fix snapshot. */
internal data class LocationSnapshot(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val altitudeMeters: Double,
    val provider: String,
    val timestampMillis: Long,
)

/** Single-shot step-counter reading snapshot. */
internal data class StepCounterSnapshot(
    val stepsSinceBoot: Long,
    val sensorName: String,
    val timestampMillis: Long,
)

/** Injectable location backend so unit tests can exercise coarse/fine/timeout/cancel paths. */
internal fun interface LocationFixFetcher {
    suspend fun fetch(scope: String, accuracy: String, timeoutMs: Long): LocationSnapshot?
}

/** Injectable step counter backend so unit tests can exercise missing sensor, timeout, and readings. */
internal fun interface StepCounterReader {
    suspend fun readSnapshot(timeoutMs: Long): StepCounterSnapshot?
}

/** Provides `location.current` and `motion.steps`. */
internal class AndroidLocationAndMotionProvider(
    private val locationFetcher: LocationFixFetcher,
    private val stepCounterReader: StepCounterReader,
) {
    suspend fun locationCurrent(args: JSONObject, scope: String): PhoneToolPayload {
        val accuracy = PhoneToolEnvelope.text(args, "accuracy", required = false, limit = 12) ?: "city"
        if (accuracy != ACCURACY_CITY && accuracy != ACCURACY_PRECISE) {
            throw PhoneToolException(PhoneToolError.InvalidArguments("accuracy 仅支持 city 或 precise"))
        }
        val timeoutMs = PhoneToolEnvelope.integer(
            obj = args,
            key = "timeoutMs",
            default = DEFAULT_LOCATION_TIMEOUT_MS,
            minimum = MIN_LOCATION_TIMEOUT_MS,
            maximum = MAX_LOCATION_TIMEOUT_MS,
        ).toLong()

        val fix = locationFetcher.fetch(scope = scope, accuracy = accuracy, timeoutMs = timeoutMs)
            ?: throw PhoneToolException(
                PhoneToolError.Unavailable(PhoneCapability.LOCATION.id, "定位超时或未获取到位置"),
            )

        val data = JSONObject()
            .put("lat", fix.latitude)
            .put("lng", fix.longitude)
            .put("latitude", fix.latitude)
            .put("longitude", fix.longitude)
            .put("accuracyM", fix.accuracyMeters.toDouble())
            .put("altitude", fix.altitudeMeters)
            .put("provider", fix.provider)
            .put("at", PhoneToolEnvelope.iso8601(fix.timestampMillis))
        return PhoneToolPayload(data = data, scope = scope)
    }

    suspend fun motionSteps(args: JSONObject): PhoneToolPayload {
        val timeoutMs = PhoneToolEnvelope.integer(
            obj = args,
            key = "timeoutMs",
            default = DEFAULT_MOTION_TIMEOUT_MS,
            minimum = MIN_MOTION_TIMEOUT_MS,
            maximum = MAX_MOTION_TIMEOUT_MS,
        ).toLong()

        val reading = stepCounterReader.readSnapshot(timeoutMs = timeoutMs)
            ?: throw PhoneToolException(PhoneToolError.NoData("未收到计步传感器读数"))

        val data = JSONObject()
            .put("stepsSinceBoot", reading.stepsSinceBoot)
            .put("sensorName", reading.sensorName)
            .put("at", PhoneToolEnvelope.iso8601(reading.timestampMillis))
        return PhoneToolPayload(data = data)
    }

    companion object {
        const val ACCURACY_CITY: String = "city"
        const val ACCURACY_PRECISE: String = "precise"
        const val DEFAULT_LOCATION_TIMEOUT_MS: Int = 8_000
        const val MIN_LOCATION_TIMEOUT_MS: Int = 1_000
        const val MAX_LOCATION_TIMEOUT_MS: Int = 15_000
        const val DEFAULT_MOTION_TIMEOUT_MS: Int = 2_000
        const val MIN_MOTION_TIMEOUT_MS: Int = 200
        const val MAX_MOTION_TIMEOUT_MS: Int = 10_000

        /**
         * Selects the ordered candidate location providers for [scope] and [accuracy].
         *
         * Security rule: when `scope == "limited"` (only `ACCESS_COARSE_LOCATION`
         * granted, no `ACCESS_FINE_LOCATION`), `LocationManager.GPS_PROVIDER` is
         * strictly excluded to prevent SecurityException crashes.
         */
        fun selectCandidateProviders(
            scope: String,
            accuracy: String,
            sdkInt: Int,
            enabledProviders: Set<String>,
        ): List<String> {
            val fused = if (sdkInt >= Build.VERSION_CODES.S) LocationManager.FUSED_PROVIDER else null
            val preferred = if (scope == AndroidPhoneCapabilityGate.SCOPE_LIMITED) {
                listOfNotNull(fused, LocationManager.NETWORK_PROVIDER)
            } else if (accuracy == ACCURACY_PRECISE) {
                listOfNotNull(LocationManager.GPS_PROVIDER, fused, LocationManager.NETWORK_PROVIDER)
            } else {
                listOfNotNull(LocationManager.NETWORK_PROVIDER, fused, LocationManager.GPS_PROVIDER)
            }
            return preferred.filter { it in enabledProviders }
        }

        fun create(context: Context): AndroidLocationAndMotionProvider {
            val appContext = context.applicationContext ?: context
            return AndroidLocationAndMotionProvider(
                locationFetcher = AndroidLocationFixFetcher(appContext),
                stepCounterReader = AndroidStepCounterReader(appContext),
            )
        }
    }
}

private class AndroidLocationFixFetcher(
    private val context: Context,
) : LocationFixFetcher {
    @SuppressLint("MissingPermission")
    override suspend fun fetch(scope: String, accuracy: String, timeoutMs: Long): LocationSnapshot? {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: throw PhoneToolException(
                PhoneToolError.Unavailable(PhoneCapability.LOCATION.id, "系统定位服务不可用"),
            )
        val enabled = runCatching { lm.getProviders(true).toSet() }.getOrElse { emptySet() }
        val candidates = AndroidLocationAndMotionProvider.selectCandidateProviders(
            scope = scope,
            accuracy = accuracy,
            sdkInt = Build.VERSION.SDK_INT,
            enabledProviders = enabled,
        )
        val provider = candidates.firstOrNull()
            ?: throw PhoneToolException(
                PhoneToolError.Unavailable(PhoneCapability.LOCATION.id, "当前没有可用的定位提供器"),
            )

        val location = withTimeoutOrNull(timeoutMs) {
            requestSingleFix(lm, provider)
        } ?: return null

        return LocationSnapshot(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyMeters = location.accuracy,
            altitudeMeters = location.altitude,
            provider = location.provider ?: provider,
            timestampMillis = location.time.takeIf { it > 0L } ?: System.currentTimeMillis(),
        )
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun requestSingleFix(
        lm: LocationManager,
        provider: String,
    ): Location? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val signal = CancellationSignal()
            val executor = Executor { command -> command.run() }
            return try {
                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    cont.invokeOnCancellation { signal.cancel() }
                    lm.getCurrentLocation(provider, signal, executor) { loc ->
                        if (resumed.compareAndSet(false, true) && cont.isActive) {
                            cont.resume(loc)
                        }
                    }
                }
            } finally {
                signal.cancel()
            }
        }

        val resumed = AtomicBoolean(false)
        var registeredListener: LocationListener? = null
        return try {
            suspendCancellableCoroutine { cont ->
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        if (resumed.compareAndSet(false, true)) {
                            lm.removeUpdates(this)
                            if (cont.isActive) cont.resume(location)
                        }
                    }

                    @Deprecated("Deprecated in Android API 29")
                    override fun onStatusChanged(providerName: String?, status: Int, extras: Bundle?) = Unit

                    override fun onProviderEnabled(providerName: String) = Unit

                    override fun onProviderDisabled(providerName: String) {
                        if (resumed.compareAndSet(false, true)) {
                            lm.removeUpdates(this)
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
                registeredListener = listener
                cont.invokeOnCancellation { lm.removeUpdates(listener) }
                lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            }
        } finally {
            registeredListener?.let { lm.removeUpdates(it) }
        }
    }
}

private class AndroidStepCounterReader(
    private val context: Context,
) : StepCounterReader {
    override suspend fun readSnapshot(timeoutMs: Long): StepCounterSnapshot? {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: throw PhoneToolException(
                PhoneToolError.Unavailable(PhoneCapability.MOTION.id, "系统传感器服务不可用"),
            )
        // Secondary guard: `stepCounterPresent` may reflect TYPE_STEP_DETECTOR,
        // so `motion.steps` must explicitly verify TYPE_STEP_COUNTER exists.
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            ?: throw PhoneToolException(
                PhoneToolError.Unavailable(PhoneCapability.MOTION.id, "当前设备不支持 TYPE_STEP_COUNTER 计步传感器"),
            )

        return withTimeoutOrNull(timeoutMs) {
            var registered: SensorEventListener? = null
            try {
                suspendCancellableCoroutine { cont ->
                    val resumed = AtomicBoolean(false)
                    val listener = object : SensorEventListener {
                        override fun onSensorChanged(event: SensorEvent?) {
                            val raw = event?.values?.firstOrNull() ?: return
                            if (resumed.compareAndSet(false, true)) {
                                sm.unregisterListener(this)
                                if (cont.isActive) {
                                    cont.resume(
                                        StepCounterSnapshot(
                                            stepsSinceBoot = raw.toLong(),
                                            sensorName = sensor.name.orEmpty(),
                                            timestampMillis = System.currentTimeMillis(),
                                        ),
                                    )
                                }
                            }
                        }

                        override fun onAccuracyChanged(s: Sensor?, accuracy: Int) = Unit
                    }
                    registered = listener
                    cont.invokeOnCancellation { sm.unregisterListener(listener) }
                    val started = sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)
                    if (!started && resumed.compareAndSet(false, true)) {
                        sm.unregisterListener(listener)
                        if (cont.isActive) cont.resume(null)
                    }
                }
            } finally {
                registered?.let { sm.unregisterListener(it) }
            }
        }
    }
}
