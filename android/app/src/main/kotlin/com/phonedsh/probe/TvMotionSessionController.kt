// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import com.phonedsh.adb.TvMotionProtocol
import com.phonedsh.adb.TvMotionTransport
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class TvRemoteTab {
    REMOTE,
    APPS,
    MOTION;

    fun label(languageId: String?): String = when (this) {
        REMOTE -> TvMotionStrings.tabRemote(languageId)
        APPS -> TvMotionStrings.tabApps(languageId)
        MOTION -> TvMotionStrings.tabMotion(languageId)
    }
}

internal data class TvMotionUiState(
    val tvHost: String = "",
    val deviceName: String = "Android-1P",
    val slot: Int = 0,
    val streaming: Boolean = false,
    val wsConnected: Boolean = false,
    val assignedRole: TvMotionProtocol.AssignedRole? = null,
    val roleLabel: String = TvMotionStrings.disconnected(null),
    val primaryPressed: Boolean = false,
    val secondaryPressed: Boolean = false,
    val dsuGamepad: TvMotionProtocol.DsuGamepadState = TvMotionProtocol.DsuGamepadState(),
    val errorText: String = "",
)

/**
 * Maps Android hardware volume buttons to GameOnTV Primary (Volume +) and Secondary (Volume -).
 * Returns `true` when consumed so the system volume slider does not appear during gameplay.
 */
internal fun handleTvMotionVolumeKey(
    keyCode: Int,
    action: Int,
    repeatCount: Int,
    onButton: (button: TvMotionProtocol.Button, pressed: Boolean) -> Unit,
): Boolean {
    val button = when (keyCode) {
        KeyEvent.KEYCODE_VOLUME_UP -> TvMotionProtocol.Button.PRIMARY
        KeyEvent.KEYCODE_VOLUME_DOWN -> TvMotionProtocol.Button.SECONDARY
        else -> return false
    }
    when (action) {
        KeyEvent.ACTION_DOWN -> {
            if (repeatCount == 0) {
                onButton(button, true)
            }
        }
        KeyEvent.ACTION_UP -> {
            onButton(button, false)
        }
    }
    return true
}

/**
 * Android 100 Hz SensorManager + Hybrid WS/UDP controller for GameOnTV (`phone-imu-protocol.md` v1).
 */
internal class TvMotionSessionController(
    context: Context,
    initialHost: String,
    private val languageId: String? = null,
) : SensorEventListener {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    private val deviceUuid: UUID = run {
        val saved = prefs.getString(KEY_UUID, null)
        runCatching { saved?.let(UUID::fromString) }.getOrNull() ?: UUID.randomUUID().also {
            prefs.edit().putString(KEY_UUID, it.toString().uppercase()).apply()
        }
    }

    private val defaultName: String = run {
        val saved = prefs.getString(KEY_NAME, null)?.trim().orEmpty()
        if (saved.isNotEmpty()) saved
        else Build.MODEL?.trim()?.takeIf { it.isNotEmpty() } ?: "Android-1P"
    }

    private val _state = MutableStateFlow(
        TvMotionUiState(
            tvHost = normalizeHost(initialHost),
            deviceName = defaultName,
            roleLabel = TvMotionStrings.disconnected(languageId),
        ),
    )
    val state: StateFlow<TvMotionUiState> = _state.asStateFlow()

    private val transport = TvMotionTransport(
        deviceUuid = deviceUuid,
        clockMs = { SystemClock.elapsedRealtime() },
    )

    private val lastAccelMs2 = FloatArray(3) { if (it == 1) 9.80665f else 0f }
    private val lastGyroRadS = FloatArray(3)
    private var hasGyroSensor = false
    private var lastEmitNs = 0L

    init {
        transport.setListener(
            object : TvMotionTransport.Listener {
                override fun onWebSocketStateChanged(connected: Boolean, note: String) {
                    _state.update { it.copy(wsConnected = connected) }
                }

                override fun onRoleChanged(role: TvMotionProtocol.AssignedRole?, label: String) {
                    val localized = if (role != null) {
                        TvMotionStrings.slotOnline(languageId, _state.value.slot)
                    } else if (label == "未连接") {
                        TvMotionStrings.disconnected(languageId)
                    } else if (label == "连接中…") {
                        TvMotionStrings.connecting(languageId)
                    } else {
                        label
                    }
                    _state.update { it.copy(assignedRole = role, roleLabel = localized) }
                }

                override fun onRttMeasured(rttMs: Int) = Unit
            },
        )
    }

    fun updateHost(host: String) {
        _state.update { it.copy(tvHost = host) }
    }

    fun updateDeviceName(name: String) {
        _state.update { it.copy(deviceName = name) }
        prefs.edit().putString(KEY_NAME, name.trim()).apply()
    }

    fun updateSlot(slot: Int) {
        val clamped = slot.coerceIn(0, 3)
        _state.update {
            it.copy(
                slot = clamped,
                roleLabel = if (it.streaming && it.wsConnected) TvMotionStrings.slotOnline(languageId, clamped) else it.roleLabel,
                dsuGamepad = it.dsuGamepad.copy(slot = clamped),
            )
        }
        transport.setDsuSlot(clamped)
    }

    fun start() {
        val host = normalizeHost(_state.value.tvHost)
        if (host.isEmpty()) {
            _state.update { it.copy(errorText = TvMotionStrings.enterTvLanIp(languageId)) }
            return
        }
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        if (accel == null && gyro == null) {
            _state.update { it.copy(errorText = TvMotionStrings.sensorUnavailable(languageId)) }
            return
        }

        val targetSlot = _state.value.slot.coerceIn(0, 3)
        stop()
        hasGyroSensor = gyro != null
        lastEmitNs = 0L

        _state.update {
            it.copy(
                tvHost = host,
                slot = targetSlot,
                streaming = true,
                wsConnected = false,
                assignedRole = null,
                roleLabel = TvMotionStrings.connecting(languageId),
                dsuGamepad = TvMotionProtocol.DsuGamepadState(slot = targetSlot, connected = true),
                errorText = "",
            )
        }

        // Standard Cemuhook DSU v1001 Mode A zero-config push to <tv-ip>:26760
        // (drives W3C Gamepad + DeviceOrientation/DeviceMotion + legacy MotionWire games).
        transport.startDsu(
            host = host,
            slot = targetSlot,
            dsuPort = TvMotionProtocol.DSU_DEFAULT_PORT,
        )
        // Request 100 Hz (10,000 us) on both accel & gyro.
        accel?.let { sensorManager.registerListener(this, it, 10_000) }
        gyro?.let { sensorManager.registerListener(this, it, 10_000) }
    }

    fun releaseButtons() {
        val prev = _state.value.dsuGamepad
        for (btn in TvMotionProtocol.DsuButton.entries) {
            if (prev.isPressed(btn)) {
                transport.setDsuButton(btn, false)
            }
        }
        _state.update {
            it.copy(
                primaryPressed = false,
                secondaryPressed = false,
                dsuGamepad = it.dsuGamepad.released(),
            )
        }
    }

    fun stop() {
        releaseButtons()
        sensorManager.unregisterListener(this)
        transport.stop()
        _state.update {
            it.copy(
                streaming = false,
                wsConnected = false,
                assignedRole = null,
                roleLabel = TvMotionStrings.disconnected(languageId),
                primaryPressed = false,
                secondaryPressed = false,
                dsuGamepad = it.dsuGamepad.released(),
            )
        }
    }

    fun destroy() {
        stop()
        transport.destroy()
    }

    fun setButton(button: TvMotionProtocol.Button, pressed: Boolean) {
        val dsuBtn = when (button) {
            TvMotionProtocol.Button.PRIMARY -> TvMotionProtocol.DsuButton.A
            TvMotionProtocol.Button.SECONDARY -> TvMotionProtocol.DsuButton.B
        }
        setDsuButton(dsuBtn, pressed)
    }

    fun setDsuButton(button: TvMotionProtocol.DsuButton, pressed: Boolean) {
        val current = _state.value
        if (current.dsuGamepad.isPressed(button) == pressed) return
        val nextPad = current.dsuGamepad.withButton(button, pressed)
        _state.update {
            it.copy(
                dsuGamepad = nextPad,
                primaryPressed = nextPad.isPressed(TvMotionProtocol.DsuButton.A),
                secondaryPressed = nextPad.isPressed(TvMotionProtocol.DsuButton.B),
            )
        }
        transport.setDsuButton(button, pressed)
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER -> {
                lastAccelMs2[0] = event.values[0]
                lastAccelMs2[1] = event.values[1]
                lastAccelMs2[2] = event.values[2]
                if (!hasGyroSensor) emitSample(event.timestamp)
            }
            Sensor.TYPE_GYROSCOPE -> {
                lastGyroRadS[0] = event.values[0]
                lastGyroRadS[1] = event.values[1]
                lastGyroRadS[2] = event.values[2]
                emitSample(event.timestamp)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun emitSample(eventTimestampNs: Long) {
        // Cap rate at ~100 Hz (10 ms) for crisp DSU + legacy MotionWire responsiveness.
        if (lastEmitNs != 0L && eventTimestampNs - lastEmitNs < 10_000_000L) return
        lastEmitNs = eventTimestampNs

        val sample = TvMotionProtocol.Sample.fromAndroidSensors(
            accelXMs2 = lastAccelMs2[0],
            accelYMs2 = lastAccelMs2[1],
            accelZMs2 = lastAccelMs2[2],
            gyroXRadS = lastGyroRadS[0],
            gyroYRadS = lastGyroRadS[1],
            gyroZRadS = lastGyroRadS[2],
            monotonicTimestampMs = SystemClock.elapsedRealtime(),
        )
        transport.sendDsuSample(sample, timestampUs = SystemClock.elapsedRealtimeNanos() / 1_000L)
    }

    private fun normalizeHost(raw: String): String {
        val trimmed = raw.trim()
        val colon = trimmed.lastIndexOf(':')
        return if (colon > 0 && !trimmed.contains(']')) trimmed.substring(0, colon) else trimmed
    }

    private companion object {
        const val PREFS_NAME = "pdsh_tv_motion"
        const val KEY_UUID = "device_uuid"
        const val KEY_NAME = "device_name"
    }
}
