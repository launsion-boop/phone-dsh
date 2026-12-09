// SPDX-License-Identifier: MIT
// phone-dsh — :app / com.phonedsh.probe.meeting:
// Android BLE GATT client for TonoLink control service (`5DBD66EC-...`, `PhoneAgent-XXXX`).

package com.phonedsh.probe.meeting

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.phonedsh.domain.device.tonolink.meeting.AudioNotifyDemux
import com.phonedsh.domain.device.tonolink.meeting.AudioNotifyPacket
import com.phonedsh.domain.device.tonolink.meeting.MeetingAudioFrame
import com.phonedsh.domain.device.tonolink.meeting.MeetingGattSpec
import com.phonedsh.domain.device.tonolink.meeting.MeetingStatusLine
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

public enum class TonoLinkBlePhase {
    DISCONNECTED,
    SCANNING,
    CONNECTING,
    READY,
}

public data class TonoLinkBleState(
    public val phase: TonoLinkBlePhase = TonoLinkBlePhase.DISCONNECTED,
    public val deviceName: String = "",
    public val deviceAddress: String = "",
    public val negotiatedMtu: Int = 23,
    public val statusMessage: String = "未连接 Link 硬件",
)

public interface TonoLinkMeetingBleListener {
    public fun onConnected(deviceName: String, isReconnect: Boolean)
    public fun onDisconnected(reason: String)
    public fun onStatusLine(parsed: MeetingStatusLine, rawLine: String)
    public fun onMeetingAudioFrame(frame: MeetingAudioFrame)
    public fun onInvalidMeetingFrame(raw: ByteArray) {}
    public fun onCallAudioPacket(raw: ByteArray) {}
    public fun onLegacyListenPacket(raw: ByteArray) {}
}

/**
 * Serialized BLE GATT client for TonoLink `PhoneAgent-XXXX` (`5DBD66EC-...`):
 * - Requests ATT MTU >= 247 so 60 ms Opus meeting frames (~197 B) arrive without fragmentation.
 * - Subscribes to `status` (`4DF6DE7E-...`) and `audio` (`7A1C9E52-...`) CCCDs sequentially.
 * - Serializes UTF-8 control writes to `cmd` (`2D0EA61C-...`) with `WRITE_TYPE_DEFAULT`.
 * - Demultiplexes `audio` notifications through [AudioNotifyDemux], preserving `0xCA 0x11`
 *   call packets and legacy short-voice `listen` packets alongside `0xA5 0x52` meeting frames.
 */
@SuppressLint("MissingPermission")
public class TonoLinkMeetingBleClient(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val cmdSeqCounter = AtomicInteger(0)

    private val _state = MutableStateFlow(TonoLinkBleState())
    public val state: StateFlow<TonoLinkBleState> = _state.asStateFlow()

    @Volatile
    private var listener: TonoLinkMeetingBleListener? = null

    private var activeGatt: BluetoothGatt? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    private var statusChar: BluetoothGattCharacteristic? = null
    private var audioChar: BluetoothGattCharacteristic? = null
    private var activeScanCallback: ScanCallback? = null
    private var lastDeviceAddress: String? = null

    private val pendingCmdWrites = ArrayDeque<ByteArray>()
    private var writeInFlight: Boolean = false
    private var subscribingPhase: Int = 0 // 0=none, 1=status CCCD, 2=audio CCCD
    private var statusLineBuf = StringBuilder()

    public fun setListener(listener: TonoLinkMeetingBleListener?) {
        this.listener = listener
    }

    public fun nextCommandSeq(): Int = cmdSeqCounter.getAndIncrement() and 0xFFFF

    public fun isReady(): Boolean = _state.value.phase == TonoLinkBlePhase.READY

    public fun hasPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                appContext.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        } else {
            appContext.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }
    }

    /** Scans for a nearby `PhoneAgent-XXXX` or `5DBD66EC-...` Link board and connects automatically. */
    public fun scanAndConnect(): Boolean {
        if (!hasPermissions()) {
            updateState { it.copy(phase = TonoLinkBlePhase.DISCONNECTED, statusMessage = "缺少蓝牙扫描/连接权限，请先在系统设置中授予附近设备权限") }
            return false
        }
        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            updateState { it.copy(phase = TonoLinkBlePhase.DISCONNECTED, statusMessage = "手机蓝牙未开启") }
            return false
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            updateState { it.copy(phase = TonoLinkBlePhase.DISCONNECTED, statusMessage = "BLE 扫描器不可用") }
            return false
        }

        disconnectInternal("开始重新扫描")
        val gen = generation.incrementAndGet()
        updateState { it.copy(phase = TonoLinkBlePhase.SCANNING, statusMessage = "正在搜索 PhoneAgent Link 设备…") }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (generation.get() != gen) return
                val device = result.device ?: return
                val record = result.scanRecord
                val advName = record?.deviceName ?: runCatching { device.name }.getOrNull().orEmpty()
                val uuids = record?.serviceUuids?.map { it.uuid }.orEmpty()
                val matchesUuid = uuids.any { it == MeetingGattSpec.SERVICE_UUID }
                val matchesName = advName.startsWith(MeetingGattSpec.DEVICE_NAME_PREFIX, ignoreCase = true)
                if (!matchesUuid && !matchesName) return

                stopScanInternal()
                connectDevice(device, advName.ifBlank { MeetingGattSpec.DEVICE_NAME_PREFIX + device.address.takeLast(5).replace(":", "") })
            }

            override fun onScanFailed(errorCode: Int) {
                if (generation.get() != gen) return
                stopScanInternal()
                updateState {
                    it.copy(
                        phase = TonoLinkBlePhase.DISCONNECTED,
                        statusMessage = "BLE 扫描失败（错误码 $errorCode）",
                    )
                }
            }
        }
        activeScanCallback = callback
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        return runCatching {
            scanner.startScan(null, settings, callback)
            true
        }.getOrElse { err ->
            activeScanCallback = null
            updateState {
                it.copy(
                    phase = TonoLinkBlePhase.DISCONNECTED,
                    statusMessage = "无法启动扫描：${err.message ?: "未知错误"}",
                )
            }
            false
        }
    }

    /** Connects directly to a specific already-bound Xiaozhi Link board without scanning terminology. */
    public fun reconnectBoundBoard(
        targetName: String,
        targetAddress: String? = null,
        timeoutMs: Long = 10_000L,
    ): Boolean {
        val cleanName = targetName.trim()
        val cleanAddress = targetAddress?.trim()?.takeIf { it.isNotEmpty() }
        if (!hasPermissions()) {
            updateState {
                it.copy(
                    phase = TonoLinkBlePhase.DISCONNECTED,
                    statusMessage = "缺少蓝牙连接权限，请先在系统设置中授予附近设备权限",
                )
            }
            return false
        }
        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            updateState { it.copy(phase = TonoLinkBlePhase.DISCONNECTED, statusMessage = "手机蓝牙未开启") }
            return false
        }
        // Prefer direct GATT reconnect by known BLE address when available.
        if (cleanAddress != null) {
            val remote = runCatching { adapter.getRemoteDevice(cleanAddress) }.getOrNull()
            if (remote != null) {
                return connectDevice(remote, cleanName.ifEmpty { "小智Link" })
            }
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            updateState {
                it.copy(
                    phase = TonoLinkBlePhase.DISCONNECTED,
                    statusMessage = RECONNECT_FAILED_MESSAGE,
                )
            }
            return false
        }
        disconnectInternal("准备重新连接")
        val gen = generation.incrementAndGet()
        val display = cleanName.ifEmpty { "小智Link" }
        updateState {
            it.copy(
                phase = TonoLinkBlePhase.CONNECTING,
                deviceName = display,
                statusMessage = "正在重新连接 $display…",
            )
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val timeoutRunnable = Runnable {
            if (generation.get() == gen && _state.value.phase == TonoLinkBlePhase.CONNECTING) {
                stopScanInternal()
                updateState {
                    it.copy(
                        phase = TonoLinkBlePhase.DISCONNECTED,
                        statusMessage = RECONNECT_FAILED_MESSAGE,
                    )
                }
            }
        }
        handler.postDelayed(timeoutRunnable, timeoutMs)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (generation.get() != gen) return
                val device = result.device ?: return
                val advName = result.scanRecord?.deviceName ?: runCatching { device.name }.getOrNull().orEmpty()
                val matchesAddr = cleanAddress != null && device.address.equals(cleanAddress, ignoreCase = true)
                val matchesName = cleanName.isNotEmpty() && advName.equals(cleanName, ignoreCase = true)
                if (!matchesAddr && !matchesName) return
                handler.removeCallbacks(timeoutRunnable)
                stopScanInternal()
                connectDevice(device, advName.ifBlank { display })
            }

            override fun onScanFailed(errorCode: Int) {
                if (generation.get() != gen) return
                handler.removeCallbacks(timeoutRunnable)
                stopScanInternal()
                updateState {
                    it.copy(
                        phase = TonoLinkBlePhase.DISCONNECTED,
                        statusMessage = RECONNECT_FAILED_MESSAGE,
                    )
                }
            }
        }
        activeScanCallback = callback
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        return runCatching {
            scanner.startScan(null, settings, callback)
            true
        }.getOrElse {
            handler.removeCallbacks(timeoutRunnable)
            activeScanCallback = null
            updateState {
                it.copy(
                    phase = TonoLinkBlePhase.DISCONNECTED,
                    statusMessage = RECONNECT_FAILED_MESSAGE,
                )
            }
            false
        }
    }

    /** Connects directly to an already-discovered [BluetoothDevice] (e.g. handed off by Bluetooth page). */
    public fun connectDevice(device: BluetoothDevice, displayName: String? = null): Boolean {
        if (!hasPermissions()) {
            updateState { it.copy(phase = TonoLinkBlePhase.DISCONNECTED, statusMessage = "缺少蓝牙连接权限") }
            return false
        }
        stopScanInternal()
        disconnectInternal("切换蓝牙连接")
        val gen = generation.incrementAndGet()
        val resolvedName = displayName?.takeIf { it.isNotBlank() }
            ?: runCatching { device.name }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: "PhoneAgent"
        val isReconnect = lastDeviceAddress != null && lastDeviceAddress == device.address
        lastDeviceAddress = device.address

        updateState {
            it.copy(
                phase = TonoLinkBlePhase.CONNECTING,
                deviceName = resolvedName,
                deviceAddress = device.address,
                statusMessage = "正在连接 $resolvedName…",
            )
        }

        val gattCallback = buildGattCallback(gen, resolvedName, isReconnect)
        val gatt = runCatching {
            device.connectGatt(appContext, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()
        if (gatt == null) {
            updateState {
                it.copy(
                    phase = TonoLinkBlePhase.DISCONNECTED,
                    statusMessage = "无法创建 GATT 连接",
                )
            }
            return false
        }
        synchronized(lock) {
            if (generation.get() == gen) {
                activeGatt = gatt
            } else {
                runCatching { gatt.disconnect() }
                runCatching { gatt.close() }
                return false
            }
        }
        return true
    }

    /** Queues one UTF-8 command frame for serialized Write-with-Response on `cmd`. */
    public fun enqueueCommand(wireBytes: ByteArray): Boolean {
        synchronized(lock) {
            if (activeGatt == null || cmdChar == null || _state.value.phase != TonoLinkBlePhase.READY) {
                return false
            }
            pendingCmdWrites.addLast(wireBytes.copyOf())
            if (!writeInFlight) {
                drainNextWriteLocked()
            }
            return true
        }
    }

    public fun disconnect(reason: String = "已主动断开") {
        stopScanInternal()
        disconnectInternal(reason)
        updateState {
            it.copy(
                phase = TonoLinkBlePhase.DISCONNECTED,
                statusMessage = reason,
            )
        }
        listener?.onDisconnected(reason)
    }

    private fun buildGattCallback(
        cbGen: Long,
        deviceName: String,
        isReconnect: Boolean,
    ): BluetoothGattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (generation.get() != cbGen) return
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                updateState { it.copy(statusMessage = "已连接 $deviceName，正在协商 MTU 247…") }
                val requested = runCatching { gatt.requestMtu(MeetingGattSpec.REQUESTED_MTU) }.getOrDefault(false)
                if (!requested) {
                    runCatching { gatt.discoverServices() }
                }
            } else {
                val reason = if (status == BluetoothGatt.GATT_SUCCESS) "Link 已断开" else "连接断开（GATT=$status）"
                disconnectInternal(reason)
                updateState { it.copy(phase = TonoLinkBlePhase.DISCONNECTED, statusMessage = reason) }
                listener?.onDisconnected(reason)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (generation.get() != cbGen) return
            val effectiveMtu = if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) mtu else 23
            updateState { it.copy(negotiatedMtu = effectiveMtu, statusMessage = "MTU=$effectiveMtu，正在发现录音服务…") }
            if (!runCatching { gatt.discoverServices() }.getOrDefault(false)) {
                disconnect("服务发现启动失败")
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (generation.get() != cbGen) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnect("服务发现失败（status=$status）")
                return
            }
            val service = gatt.getService(MeetingGattSpec.SERVICE_UUID)
            if (service == null) {
                disconnect("设备未暴露 TonoLink 控制服务 (5DBD66EC)")
                return
            }
            val cCmd = service.getCharacteristic(MeetingGattSpec.CMD_UUID)
            val cStatus = service.getCharacteristic(MeetingGattSpec.STATUS_UUID)
            val cAudio = service.getCharacteristic(MeetingGattSpec.AUDIO_UUID)
            if (cCmd == null || cStatus == null || cAudio == null) {
                disconnect("控制服务缺少 cmd / status / audio 特征")
                return
            }
            synchronized(lock) {
                cmdChar = cCmd
                statusChar = cStatus
                audioChar = cAudio
                subscribingPhase = 1
            }
            updateState { it.copy(statusMessage = "正在订阅 status 加密通知…") }
            if (!enableNotification(gatt, cStatus)) {
                disconnect("订阅 status 通知失败")
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (generation.get() != cbGen) return
            if (descriptor.uuid != MeetingGattSpec.CCCD_UUID) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                disconnect("CCCD 订阅失败（status=$status，请确认蓝牙配对加密）")
                return
            }
            val nextAudio: BluetoothGattCharacteristic? = synchronized(lock) {
                when (subscribingPhase) {
                    1 -> {
                        subscribingPhase = 2
                        audioChar
                    }
                    2 -> {
                        subscribingPhase = 0
                        null
                    }
                    else -> null
                }
            }
            if (nextAudio != null) {
                updateState { it.copy(statusMessage = "正在订阅 audio 音频流通知…") }
                if (!enableNotification(gatt, nextAudio)) {
                    disconnect("订阅 audio 通知失败")
                }
            } else {
                updateState {
                    it.copy(
                        phase = TonoLinkBlePhase.READY,
                        statusMessage = "已就绪 · $deviceName (MTU ${it.negotiatedMtu})",
                    )
                }
                listener?.onConnected(deviceName, isReconnect)
            }
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (generation.get() != cbGen || characteristic.uuid != MeetingGattSpec.CMD_UUID) return
            synchronized(lock) {
                writeInFlight = false
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    drainNextWriteLocked()
                }
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            if (generation.get() != cbGen) return
            handleNotification(characteristic.uuid, value.copyOf())
        }

        @Suppress("DEPRECATION")
        @Deprecated("Pre-API-33 callback")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU || generation.get() != cbGen) return
            val bytes = characteristic.value?.copyOf() ?: return
            handleNotification(characteristic.uuid, bytes)
        }
    }

    private fun handleNotification(charUuid: UUID, bytes: ByteArray) {
        when (charUuid) {
            MeetingGattSpec.STATUS_UUID -> {
                val text = String(bytes, StandardCharsets.UTF_8)
                val lines = extractLines(text)
                for (line in lines) {
                    val parsed = MeetingStatusLine.parse(line)
                    listener?.onStatusLine(parsed, line)
                }
            }

            MeetingGattSpec.AUDIO_UUID -> {
                when (val demuxed = AudioNotifyDemux.demux(bytes)) {
                    is AudioNotifyPacket.Meeting -> listener?.onMeetingAudioFrame(demuxed.frame)
                    is AudioNotifyPacket.InvalidMeeting -> listener?.onInvalidMeetingFrame(demuxed.raw)
                    is AudioNotifyPacket.Call -> listener?.onCallAudioPacket(demuxed.raw)
                    is AudioNotifyPacket.Listen -> listener?.onLegacyListenPacket(demuxed.raw)
                }
            }
        }
    }

    private fun extractLines(chunk: String): List<String> {
        // Most status notifications carry a single complete line without trailing '\n',
        // while multi-line chunks may be '\n'-delimited.
        if (!chunk.contains('\n')) {
            val trimmed = chunk.trim()
            return if (trimmed.isEmpty()) emptyList() else listOf(trimmed)
        }
        val out = ArrayList<String>()
        synchronized(lock) {
            statusLineBuf.append(chunk)
            while (true) {
                val nl = statusLineBuf.indexOf("\n")
                if (nl < 0) break
                val line = statusLineBuf.substring(0, nl).trim()
                statusLineBuf.delete(0, nl + 1)
                if (line.isNotEmpty()) out.add(line)
            }
            if (statusLineBuf.isNotEmpty()) {
                val rem = statusLineBuf.toString().trim()
                statusLineBuf.clear()
                if (rem.isNotEmpty()) out.add(rem)
            }
        }
        return out
    }

    private fun enableNotification(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic): Boolean {
        if (!runCatching { gatt.setCharacteristicNotification(characteristic, true) }.getOrDefault(false)) {
            return false
        }
        val cccd = characteristic.getDescriptor(MeetingGattSpec.CCCD_UUID) ?: return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    gatt.writeDescriptor(cccd)
                }
            }
        }.getOrDefault(false)
    }

    private fun drainNextWriteLocked() {
        val gatt = activeGatt ?: return
        val ch = cmdChar ?: return
        val next = pendingCmdWrites.pollFirst() ?: return
        writeInFlight = true
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(ch, next, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    ch.value = next
                    gatt.writeCharacteristic(ch)
                }
            }
        }.getOrDefault(false)
        if (!ok) {
            writeInFlight = false
        }
    }

    private fun stopScanInternal() {
        val cb = activeScanCallback ?: return
        activeScanCallback = null
        runCatching { bluetoothAdapter()?.bluetoothLeScanner?.stopScan(cb) }
    }

    private fun disconnectInternal(reason: String) {
        val old: BluetoothGatt?
        synchronized(lock) {
            generation.incrementAndGet()
            old = activeGatt
            activeGatt = null
            cmdChar = null
            statusChar = null
            audioChar = null
            pendingCmdWrites.clear()
            writeInFlight = false
            subscribingPhase = 0
            statusLineBuf.clear()
        }
        if (old != null) {
            runCatching { old.disconnect() }
            runCatching { old.close() }
        }
    }

    private fun bluetoothAdapter(): BluetoothAdapter? {
        val mgr = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter
    }

    private fun updateState(transform: (TonoLinkBleState) -> TonoLinkBleState) {
        _state.value = transform(_state.value)
    }

    public companion object {
        public const val RECONNECT_FAILED_MESSAGE: String =
            "未能连接到小智 Link，请确认设备已通电并靠近手机后重试。"
    }
}
