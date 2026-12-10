// SPDX-License-Identifier: MIT
package com.phonedsh.probe

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.phonedsh.domain.connector.ble.BleScanCandidate
import com.phonedsh.domain.connector.ble.BleScanPhase
import com.phonedsh.domain.connector.ble.BleScanSnapshot
import com.phonedsh.domain.connector.ble.StandardBleFailure
import com.phonedsh.domain.connector.ble.StandardBleProfile
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.ui.page.BluetoothDeviceFact
import com.phonedsh.ui.page.BluetoothDevicePhase
import com.phonedsh.ui.page.BluetoothFacts
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Scan permission readiness for live BLE discovery (`spec/bot/v1/tool-contracts.md` §12). */
internal enum class BleScanPermissionState {
    GRANTED,
    PERMISSION_REQUIRED,
    LOCATION_DISABLED,
}

/**
 * The Bluetooth devices page's process-owned store: scan through the existing
 * [BleScanCoordinator] lease and standard GATT per `spec/device/v1/android-standard-gatt.md`.
 *
 * Main-thread only. Every GATT callback is posted to the main looper and accepted
 * only for the [Conn] whose current [BluetoothGatt] delivered it. No Link channel,
 * task, identity, bonding or agent tool lives here (GAP-20 keeps those `target`).
 */
@SuppressLint("MissingPermission") // every platform call is guarded by connectPermitted()
internal class AndroidBleDevices internal constructor(
    private val context: Context,
    private val clock: () -> Long = { SystemClock.elapsedRealtime() },
    private val scheduleDelayed: ((Long, Runnable) -> (() -> Unit))? = null,
    private val scanPermittedOverride: (() -> Boolean)? = null,
    private val locationEnabledOverride: (() -> Boolean)? = null,
    private val sdkInt: Int = Build.VERSION.SDK_INT,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val scanPublishThrottleMs: Long = 0L,
    private val connectGattOp: (BluetoothDevice, Context, BluetoothGattCallback) -> BluetoothGatt? = { device, ctx, cb ->
        device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
    },
) {
    @Volatile
    private var onTonoLinkMeetingDeviceConnected: ((BluetoothDevice, String) -> Unit)? = null

    fun setTonoLinkMeetingDeviceHandler(handler: ((BluetoothDevice, String) -> Unit)?) {
        onTonoLinkMeetingDeviceConnected = handler
    }

    /**
     * Bounded, TTL-backed scan lease for non-Bluetooth-page callers (e.g. `DiscoverDevices`).
     * Closing is idempotent; TTL auto-expiry prevents leaks on coroutine cancellation or crash.
     */
    internal interface ScanLease : AutoCloseable {
        val id: String
        val reason: String
        val active: Boolean
        override fun close()
    }

    private inner class ActiveScanLease(
        override val id: String,
        override val reason: String,
        val expiresAtMs: Long,
    ) : ScanLease {
        override var active: Boolean = true
        var cancelTimer: (() -> Unit)? = null

        override fun close() {
            if (!active) return
            active = false
            cancelTimer?.invoke()
            cancelTimer = null
            scanLeases.remove(id)
            reconcile()
        }
    }

    private var lastScanPublishMs: Long = 0L
    private var pendingScanPublish: Runnable? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val mutable = MutableStateFlow(BluetoothFacts(available = false, status = "打开此页后可扫描"))
    val facts: StateFlow<BluetoothFacts> = mutable.asStateFlow()
    private val mutableScan = MutableStateFlow(BleScanSnapshot())
    val scanSnapshot: StateFlow<BleScanSnapshot> = mutableScan.asStateFlow()

    private var host: BleScanCoordinator.Host? = null
    private var requestConnectPermission: ((String) -> Unit)? = null
    private var page: BleScanCoordinator.Page? = null
    /**
     * Mounted Bluetooth routes. An Activity recreation may dispose the old route
     * after the new one mounted, so visibility is a count, never a boolean.
     */
    private var visibleRoutes = 0
    private val scanLeases = LinkedHashMap<String, ActiveScanLease>()
    private var pageJob: Job? = null
    private var scan = BleScanSnapshot()
    private var retainedCandidates: List<BleScanCandidate> = emptyList()
    private var pendingConnectId: String? = null
    private val conns = LinkedHashMap<String, Conn>()
    private var message = ""

    private class PendingRead(val profile: StandardBleProfile, val characteristic: BluetoothGattCharacteristic, val timeout: Runnable)

    private inner class Conn(val id: String, var name: String, var rssi: Int, val device: BluetoothDevice) {
        var gatt: BluetoothGatt? = null
        var phase = BluetoothDevicePhase.IDLE
        var state = "未连接"
        val profiles = LinkedHashMap<StandardBleProfile, BluetoothGattCharacteristic>()
        val readings = LinkedHashMap<String, String>()
        var allowRead = false
        var allowAlert = false
        var pending: PendingRead? = null
        var connectDeadline: Runnable? = null
        val events = ArrayDeque<String>()
        fun event(text: String) { events.addLast(text); while (events.size > 5) events.removeFirst() }
    }

    // -- host binding ------------------------------------------------------

    fun attachHost(host: BleScanCoordinator.Host, requestConnect: (String) -> Unit) {
        this.host = host
        requestConnectPermission = requestConnect
        reconcile()
    }

    fun detachHost(host: BleScanCoordinator.Host) {
        if (this.host !== host) return
        this.host = null
        requestConnectPermission = null
        reconcile()
    }

    fun handle(action: PdshHostAction) {
        when (action) {
            is PdshHostAction.BluetoothPageVisible -> {
                visibleRoutes = (visibleRoutes + if (action.visible) 1 else -1).coerceAtLeast(0)
                reconcile()
            }
            is PdshHostAction.BluetoothScan -> {
                if (action.start) {
                    retainedCandidates = emptyList()
                    pendingConnectId = null
                    message = ""
                    page?.start()
                } else {
                    page?.stop()
                }
            }
            is PdshHostAction.BluetoothConnect -> connect(action.id)
            is PdshHostAction.BluetoothDisconnect -> {
                if (pendingConnectId == action.id) pendingConnectId = null
                message = ""
                conns[action.id]?.let { close(it, "已断开") }
            }
            is PdshHostAction.BluetoothGrant -> grant(action.id, action.read, action.alert)
            is PdshHostAction.BluetoothRead -> read(action.id, action.profile)
            is PdshHostAction.BluetoothAlert -> alert(action.id, action.level)
            else -> return
        }
        publish()
    }

    /**
     * System answer for `BLUETOOTH_CONNECT`. When granted while the Bluetooth
     * page lease is still mounted and a tap initiated this prompt, immediately
     * continues connecting to that target device (one-tap connect); when denied,
     * reports the denial once without retrying the permission prompt.
     */
    fun connectPermissionResult() {
        val targetId = pendingConnectId
        pendingConnectId = null
        if (!connectPermitted()) {
            message = "未获得蓝牙连接权限"
            publish()
            return
        }
        if (targetId != null && visibleRoutes > 0 && page != null) {
            message = ""
            connect(targetId)
            publish()
            return
        }
        message = ""
        publish()
    }

    /**
     * Checks whether the current process has runtime BLE scan permission (and on API ≤ 30,
     * whether system location services are enabled, which Android requires for BLE scan results).
     */
    fun scanPermissionState(): BleScanPermissionState {
        val permitted = scanPermittedOverride?.invoke() ?: run {
            val permission = if (sdkInt >= 31) {
                Manifest.permission.BLUETOOTH_SCAN
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        }
        if (!permitted) return BleScanPermissionState.PERMISSION_REQUIRED
        if (sdkInt <= 30) {
            val locationOn = locationEnabledOverride?.invoke() ?: isLocationServiceEnabled()
            if (!locationOn) return BleScanPermissionState.LOCATION_DISABLED
        }
        return BleScanPermissionState.GRANTED
    }

    private fun isLocationServiceEnabled(): Boolean {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return if (sdkInt >= 28) {
            manager.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    /** True when at least one non-expired scan lease is held. */
    fun hasActiveScanLease(): Boolean {
        pruneExpiredLeases()
        return scanLeases.isNotEmpty()
    }

    /**
     * Acquires a bounded TTL scan lease integrated with [reconcile].
     *
     * Main-thread only. Opens the single coordinator [page] through [reconcile] and starts
     * scanning if permitted and not already active; closing (or TTL expiry) lets [reconcile]
     * tear down the page once neither a visible Bluetooth route nor any lease requires it.
     */
    fun acquireScan(reason: String, ttlMs: Long): ScanLease {
        pruneExpiredLeases()
        val boundedTtl = ttlMs.coerceIn(1L, MAX_LEASE_TTL_MS)
        val lease = ActiveScanLease(
            id = UUID.randomUUID().toString(),
            reason = reason,
            expiresAtMs = clock() + boundedTtl,
        )
        scanLeases[lease.id] = lease
        val expiry = Runnable {
            if (lease.active) {
                lease.close()
            }
        }
        lease.cancelTimer = schedule(boundedTtl, expiry)
        reconcile()
        if (page != null &&
            scanPermissionState() == BleScanPermissionState.GRANTED &&
            scan.phase !in setOf(BleScanPhase.STARTING, BleScanPhase.SCANNING)
        ) {
            page?.start()
        }
        return lease
    }

    private fun schedule(delayMs: Long, runnable: Runnable): () -> Unit {
        scheduleDelayed?.let { return it(delayMs, runnable) }
        main.postDelayed(runnable, delayMs)
        return { main.removeCallbacks(runnable) }
    }

    internal fun pruneExpiredLeases() {
        val now = clock()
        val expired = scanLeases.values.filter { now >= it.expiresAtMs }
        for (lease in expired) {
            lease.active = false
            lease.cancelTimer?.invoke()
            lease.cancelTimer = null
            scanLeases.remove(lease.id)
        }
    }

    /**
     * One page lease exists only while a route is mounted OR an active scan lease is held,
     * and owned by the current host. A lease of another (destroyed) host is closed together
     * with every connection it led to; nothing survives into the new host's lease.
     */
    private fun reconcile() {
        pruneExpiredLeases()
        val current = page
        val wanted = (visibleRoutes > 0 || scanLeases.isNotEmpty()) && host != null
        if (current != null && (!wanted || current.host !== host)) {
            pendingScanPublish?.let { main.removeCallbacks(it) }; pendingScanPublish = null
            conns.values.toList().forEach { close(it, "未连接") }
            conns.clear()
            pageJob?.cancel(); pageJob = null
            current.close(); page = null
            scan = BleScanSnapshot()
            mutableScan.value = scan
            retainedCandidates = emptyList()
            pendingConnectId = null
            message = ""
        }
        if (wanted && page == null) {
            val opened = checkNotNull(host).open() as BleScanCoordinator.Page
            page = opened
            pageJob = scope.launch {
                opened.state.collect { next ->
                    val phaseChanged = scan.phase != next.phase
                    val countBefore = scan.candidates.size
                    scan = next
                    mutableScan.value = next
                    when {
                        next.phase == BleScanPhase.STARTING || next.phase == BleScanPhase.CLEANUP_REQUIRED ->
                            retainedCandidates = emptyList()
                        next.candidates.isNotEmpty() ->
                            retainedCandidates = next.candidates
                    }
                    if (phaseChanged || scanPublishThrottleMs <= 0L || (countBefore < 3 && next.candidates.size != countBefore)) {
                        publish()
                    } else {
                        scheduleThrottledPublish()
                    }
                }
            }
        }
        publish()
    }

    private fun effectiveCandidates(): List<BleScanCandidate> {
        val lease = page ?: return emptyList()
        if (scan.candidates.isNotEmpty()) return scan.candidates
        if (retainedCandidates.isEmpty()) return emptyList()
        val valid = retainedCandidates.filter { lease.platformKey(it.id) != null }
        if (valid.size != retainedCandidates.size) {
            retainedCandidates = valid
        }
        return valid
    }

    // -- connection --------------------------------------------------------

    private fun connectPermitted(): Boolean = Build.VERSION.SDK_INT < 31 ||
        context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun connect(id: String) {
        val existing = conns[id]
        if (existing != null && existing.phase != BluetoothDevicePhase.IDLE) return
        if (!connectPermitted()) {
            pendingConnectId = id
            message = "正在请求蓝牙连接权限…"
            requestConnectPermission?.invoke(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        pendingConnectId = null
        message = ""
        val lease = page ?: return
        val device = lease.platformKey(id) as? BluetoothDevice
        if (device == null) { message = "该扫描结果已失效，请重新扫描"; return }
        val candidate = effectiveCandidates().firstOrNull { it.id == id }
        lease.stop()
        val conn = Conn(id, candidate?.name ?: existing?.name ?: "未命名 BLE 设备", candidate?.rssi ?: existing?.rssi ?: 0, device)
        conns[id] = conn
        conn.phase = BluetoothDevicePhase.CONNECTING
        conn.state = "连接中"
        val deadline = Runnable {
            if (conns[id] === conn && conn.phase == BluetoothDevicePhase.CONNECTING) {
                val reason = "连接或服务发现超时"
                close(conn, reason, failureMessage = "${conn.name}：$reason")
                publish()
            }
        }
        conn.connectDeadline = deadline
        main.postDelayed(deadline, CONNECT_TIMEOUT_MS)
        val gatt = try {
            connectGattOp(device, context, callbackFor(conn))
        } catch (_: RuntimeException) { null }
        if (gatt == null) {
            val reason = "连接请求未提交"
            close(conn, reason, failureMessage = "${conn.name}：$reason")
            return
        }
        conn.gatt = gatt
    }

    private fun current(conn: Conn, gatt: BluetoothGatt): Boolean = conns[conn.id] === conn && conn.gatt === gatt

    private fun callbackFor(conn: Conn) = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (!current(conn, gatt)) return@post
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    conn.state = "已连接，正在发现服务"
                    val started = try { connectPermitted() && gatt.discoverServices() } catch (_: RuntimeException) { false }
                    if (!started) {
                        val reason = "服务发现未提交"
                        close(conn, reason, failureMessage = "${conn.name}：$reason")
                    }
                } else if (status == BluetoothGatt.GATT_SUCCESS) {
                    close(conn, "未连接")
                } else {
                    val reason = "连接断开（GATT 状态 $status）"
                    close(conn, reason, failureMessage = "${conn.name}：$reason")
                }
                publish()
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            main.post {
                if (!current(conn, gatt) || conn.phase != BluetoothDevicePhase.CONNECTING) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    val reason = "服务发现失败（GATT 状态 $status）"
                    close(conn, reason, failureMessage = "${conn.name}：$reason")
                    publish()
                    return@post
                }
                conn.connectDeadline?.let { main.removeCallbacks(it) }; conn.connectDeadline = null
                val meetingHandler = onTonoLinkMeetingDeviceConnected
                if (meetingHandler != null &&
                    gatt.getService(com.phonedsh.domain.device.tonolink.meeting.MeetingGattSpec.SERVICE_UUID) != null
                ) {
                    val targetDevice = conn.device
                    val targetName = conn.name
                    close(conn, "已连上 Link，正在打开会议录音…")
                    publish()
                    meetingHandler(targetDevice, targetName)
                    return@post
                }
                conn.profiles.clear()
                for (service in gatt.services) for (characteristic in service.characteristics) {
                    val profile = StandardBleProfile.matching(service.uuid, characteristic.uuid) ?: continue
                    val needed = if (profile == StandardBleProfile.ALERT) {
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
                    } else {
                        BluetoothGattCharacteristic.PROPERTY_READ
                    }
                    if (characteristic.properties and needed != 0 && profile !in conn.profiles) conn.profiles[profile] = characteristic
                }
                conn.phase = BluetoothDevicePhase.CONNECTED
                conn.state = "已连接"
                conn.allowRead = false
                conn.allowAlert = false
                conn.event("发现标准能力：" + (conn.profiles.keys.joinToString { it.rawValue }.ifEmpty { "无" }))
                publish()
            }
        }

        override fun onServiceChanged(gatt: BluetoothGatt) {
            main.post {
                if (current(conn, gatt)) {
                    val reason = "设备服务已变化，请重新连接"
                    close(conn, reason, failureMessage = "${conn.name}：$reason")
                    publish()
                }
            }
        }

        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            val copy = value.copyOf()
            main.post { readResult(conn, gatt, characteristic, copy, status) }
        }

        @Deprecated("Pre-API-33 delivery; API 33+ uses the value overload above")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT >= 33) return
            @Suppress("DEPRECATION") val copy = characteristic.value?.copyOf() ?: ByteArray(0)
            main.post { readResult(conn, gatt, characteristic, copy, status) }
        }
    }

    private fun readResult(conn: Conn, gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        if (!current(conn, gatt)) return
        val pending = conn.pending ?: return
        if (pending.characteristic !== characteristic) return
        conn.pending = null
        main.removeCallbacks(pending.timeout)
        val profile = pending.profile
        message = if (status != BluetoothGatt.GATT_SUCCESS) {
            val hint = if (status == GATT_INSUFFICIENT_AUTHENTICATION || status == GATT_INSUFFICIENT_ENCRYPTION) "；设备要求加密或配对" else ""
            "读取 ${profile.rawValue} 失败（GATT 状态 $status$hint）"
        } else {
            try {
                val text = profile.decode(value)
                conn.readings[profile.rawValue] = text + profile.unit
                "${profile.rawValue}: $text${profile.unit}"
            } catch (failure: StandardBleFailure) {
                "读取 ${profile.rawValue} 失败：${failure.message}"
            }
        }
        publish()
    }

    private fun grant(id: String, read: Boolean?, alert: Boolean?) {
        val conn = conns[id] ?: return
        if (conn.phase != BluetoothDevicePhase.CONNECTED) return
        if (read != null) conn.allowRead = read
        if (alert != null && StandardBleProfile.ALERT in conn.profiles) conn.allowAlert = alert
    }

    private fun read(id: String, profileName: String) {
        val conn = conns[id] ?: return
        val profile = StandardBleProfile.entries.firstOrNull { it.rawValue == profileName && it != StandardBleProfile.ALERT } ?: return
        val gatt = conn.gatt
        val characteristic = conn.profiles[profile]
        when {
            !conn.allowRead -> { message = "请先开启「允许读取标准数据」"; return }
            conn.phase != BluetoothDevicePhase.CONNECTED || gatt == null || characteristic == null -> { message = "读取不可用"; return }
            conn.pending != null -> { message = "蓝牙忙，请稍后再试"; return }
            !connectPermitted() -> { message = "未获得蓝牙连接权限"; return }
        }
        val timeout = Runnable {
            if (conns[id] === conn && conn.pending?.profile == profile) {
                close(
                    conn,
                    "读取超时，已断开",
                    failureMessage = "读取 ${profile.rawValue} 超时；已断开连接，避免迟到的结果被当成下一次读取",
                )
                publish()
            }
        }
        val submitted = try { gatt!!.readCharacteristic(characteristic) } catch (_: RuntimeException) { false }
        if (!submitted) { message = "读取未提交（蓝牙忙或不可用）"; return }
        conn.pending = PendingRead(profile, characteristic!!, timeout)
        main.postDelayed(timeout, READ_TIMEOUT_MS)
        message = "正在读取 ${profile.rawValue}…"
    }

    private fun alert(id: String, level: Int) {
        val conn = conns[id] ?: return
        val gatt = conn.gatt
        val characteristic = conn.profiles[StandardBleProfile.ALERT]
        if (!conn.allowAlert) { message = "请先开启「允许提醒控制」"; return }
        val command = try { StandardBleProfile.alertCommand(level) } catch (failure: StandardBleFailure) { message = failure.message ?: "提醒级别无效"; return }
        if (conn.phase != BluetoothDevicePhase.CONNECTED || gatt == null || characteristic == null || conn.pending != null || !connectPermitted()) {
            message = "提醒不可用或蓝牙忙"; return
        }
        val submitted = try {
            if (Build.VERSION.SDK_INT >= 33) {
                gatt.writeCharacteristic(characteristic, command, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    characteristic.value = command
                    gatt.writeCharacteristic(characteristic)
                }
            }
        } catch (_: RuntimeException) { false }
        message = if (submitted) StandardBleProfile.ALERT_SUBMITTED else "提醒未提交（蓝牙忙或不可用）"
    }

    /** Ends one generation: timers, pending read, platform object. Idempotent. */
    private fun close(conn: Conn, state: String, failureMessage: String? = null) {
        conn.connectDeadline?.let { main.removeCallbacks(it) }; conn.connectDeadline = null
        val cancelledRead = conn.pending
        conn.pending = null
        cancelledRead?.let { main.removeCallbacks(it.timeout) }
        if (failureMessage != null) {
            message = failureMessage
        } else if (cancelledRead != null) {
            message = "读取 ${cancelledRead.profile.rawValue} 未完成：连接已结束"
        }
        val gatt = conn.gatt
        conn.gatt = null
        if (gatt != null) {
            try { if (connectPermitted()) gatt.disconnect() } catch (_: RuntimeException) {}
            try { if (connectPermitted()) gatt.close() } catch (_: RuntimeException) {}
        }
        conn.phase = BluetoothDevicePhase.IDLE
        conn.state = state
        conn.profiles.clear()
        conn.allowRead = false
        conn.allowAlert = false
    }

    // -- projection --------------------------------------------------------

    private fun scanStatus(snapshot: BleScanSnapshot): String = when (snapshot.phase) {
        BleScanPhase.IDLE -> "可以扫描附近 BLE 设备"
        BleScanPhase.HOST_INACTIVE -> "应用不在前台，暂不扫描"
        BleScanPhase.BUSY -> "另一个页面正在使用蓝牙扫描"
        BleScanPhase.REQUESTING_PERMISSION, BleScanPhase.PERMISSION_PENDING -> "等待蓝牙扫描授权"
        BleScanPhase.STARTING -> "正在启动扫描"
        BleScanPhase.SCANNING -> "正在扫描（最多 15 秒）· 已发现 ${snapshot.candidates.size} 个"
        BleScanPhase.STOPPING -> "正在停止扫描"
        BleScanPhase.STOPPED -> "扫描已停止 · 共 ${snapshot.candidates.size} 个"
        BleScanPhase.PERMISSION_DENIED -> "未获得蓝牙扫描权限"
        BleScanPhase.BLUETOOTH_OFF -> "蓝牙已关闭"
        BleScanPhase.UNSUPPORTED -> "此设备不支持 BLE"
        BleScanPhase.FAILED -> "扫描失败" + if (snapshot.failure != null) "（${snapshot.failure}）" else ""
        BleScanPhase.CLEANUP_REQUIRED -> "系统扫描未确认停止；请重启应用后再扫描"
    }

    private fun scheduleThrottledPublish() {
        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = now - lastScanPublishMs
        if (elapsed >= scanPublishThrottleMs) {
            publish()
            return
        }
        if (pendingScanPublish != null) return
        val runnable = Runnable {
            pendingScanPublish = null
            publish()
        }
        pendingScanPublish = runnable
        main.postDelayed(runnable, (scanPublishThrottleMs - elapsed).coerceAtLeast(16L))
    }

    private fun publish() {
        pendingScanPublish?.let { main.removeCallbacks(it) }; pendingScanPublish = null
        lastScanPublishMs = android.os.SystemClock.elapsedRealtime()
        val candidates = effectiveCandidates()
        val shown = LinkedHashMap<String, BluetoothDeviceFact>()
        for ((id, conn) in conns) {
            if (conn.phase == BluetoothDevicePhase.IDLE && candidates.none { it.id == id }) continue
            shown[id] = BluetoothDeviceFact(
                id = id, name = conn.name, rssi = conn.rssi, phase = conn.phase, state = conn.state,
                profiles = conn.profiles.keys.map { it.rawValue }, readings = conn.readings.toMap(),
                allowRead = conn.allowRead, allowAlert = conn.allowAlert, events = conn.events.toList(),
            )
        }
        for (candidate in candidates) {
            if (candidate.id in shown) continue
            shown[candidate.id] = BluetoothDeviceFact(candidate.id, candidate.name, candidate.rssi)
        }
        mutable.value = BluetoothFacts(
            available = page != null,
            status = if (page == null) "打开此页后可扫描" else scanStatus(scan),
            scanning = scan.phase == BleScanPhase.STARTING || scan.phase == BleScanPhase.SCANNING,
            devices = shown.values.toList(),
            message = message,
        )
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val READ_TIMEOUT_MS = 10_000L
        const val MAX_LEASE_TTL_MS = 30_000L
        private const val GATT_INSUFFICIENT_AUTHENTICATION = 5
        private const val GATT_INSUFFICIENT_ENCRYPTION = 15

        private const val PRODUCTION_SCAN_PUBLISH_THROTTLE_MS = 300L

        @Volatile private var instance: AndroidBleDevices? = null
        fun get(context: Context): AndroidBleDevices =
            instance ?: synchronized(this) {
                instance ?: AndroidBleDevices(
                    context = context.applicationContext,
                    scanPublishThrottleMs = PRODUCTION_SCAN_PUBLISH_THROTTLE_MS,
                ).also { instance = it }
            }
    }
}
