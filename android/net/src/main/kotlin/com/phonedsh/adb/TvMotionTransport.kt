// SPDX-License-Identifier: MIT
package com.phonedsh.adb

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Pure Kotlin/JVM hybrid WebSocket + UDP transport for GameOnTV External Phone IMU Protocol v1.
 *
 * - WebSocket (`ws://<host>:47893`): sends `hello`, reliable `button` events, and 2s `ping`;
 *   receives `welcome`, `role`, and `pong` (computing RTT). Auto-reconnects every 3s on drop.
 * - UDP (`udp://<host>:47894` or `welcome.udpPort`): sends 40-byte Format A binary IMU frames
 *   at up to 100+ Hz on a dedicated single-thread executor so sensor callbacks never block.
 */
public class TvMotionTransport(
    private val deviceUuid: UUID,
    private val clockMs: () -> Long,
) {
    public interface Listener {
        public fun onWebSocketStateChanged(connected: Boolean, note: String)
        public fun onRoleChanged(role: TvMotionProtocol.AssignedRole?, label: String)
        public fun onRttMeasured(rttMs: Int)
    }

    private val running = AtomicBoolean(false)
    private val dsuMode = AtomicBoolean(false)
    private val dsuAcked = AtomicBoolean(false)
    private val dsuEffectiveSlot = AtomicInteger(-1)
    private val wsConnected = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private val dsuPacketNo = AtomicInteger(0)
    private val buttonsMask = AtomicInteger(0)
    private val activeUdpPort = AtomicInteger(TvMotionProtocol.DEFAULT_UDP_PORT)
    private val dsuPortRef = AtomicInteger(TvMotionProtocol.DSU_DEFAULT_PORT)
    private val targetAddress = AtomicReference<InetAddress?>(null)
    private val listenerRef = AtomicReference<Listener?>(null)
    private val dsuGamepadRef = AtomicReference(TvMotionProtocol.DsuGamepadState())
    private val lastSampleRef = AtomicReference(
        TvMotionProtocol.Sample(0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0L),
    )
    private val dsuMacBytes = TvMotionProtocol.dsuMacBytes(deviceUuid)
    private val dsuServerId = TvMotionProtocol.dsuServerId(deviceUuid)

    private var scope: CoroutineScope? = null
    private var httpClient: HttpClient? = null
    private var udpSocket: DatagramSocket? = null
    private val udpExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pdsh-tv-motion-udp").apply { isDaemon = true }
    }
    private var wsOutbound: Channel<String>? = null
    private var wsLoopJob: Job? = null
    private var dsuAckJob: Job? = null

    public fun setListener(listener: Listener?) {
        listenerRef.set(listener)
    }

    public fun start(
        host: String,
        deviceName: String,
        wsPort: Int = TvMotionProtocol.DEFAULT_WS_PORT,
        udpPort: Int = TvMotionProtocol.DEFAULT_UDP_PORT,
    ) {
        stop()
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return

        running.set(true)
        dsuMode.set(false)
        wsConnected.set(false)
        seq.set(0)
        buttonsMask.set(0)
        activeUdpPort.set(udpPort)

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        val outbound = Channel<String>(capacity = 64)
        wsOutbound = outbound

        udpSocket = runCatching { DatagramSocket() }.getOrNull()
        udpExecutor.execute {
            targetAddress.set(runCatching { InetAddress.getByName(cleanHost) }.getOrNull())
        }

        val client = HttpClient(CIO) {
            install(WebSockets)
        }
        httpClient = client

        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "tv_motion.start",
                mapOf(
                    "host" to cleanHost,
                    "ws_port" to wsPort,
                    "udp_port" to udpPort,
                    "device_id" to deviceUuid.toString().uppercase(),
                    "name" to deviceName,
                ),
            )
        }

        wsLoopJob = newScope.launch {
            while (isActive && running.get()) {
                try {
                    client.webSocket(host = cleanHost, port = wsPort, path = "/") {
                        runWebSocketSession(
                            session = this,
                            host = cleanHost,
                            deviceName = deviceName,
                            outbound = outbound,
                        )
                    }
                } catch (t: Throwable) {
                    if (running.get()) {
                        wsConnected.set(false)
                        listenerRef.get()?.onWebSocketStateChanged(
                            connected = false,
                            note = "UDP 体感推流中 · 等待电视 GameOnTV WS 响应",
                        )
                    }
                }
                if (running.get()) {
                    delay(3_000L)
                }
            }
        }
    }

    /**
     * Mode A zero-config Cemuhook DSU v1001 UDP push (`PLAYONTV_PROTOCOL.md §3`).
     * Feeds W3C Gamepad, W3C DeviceOrientation/DeviceMotion, and legacy MotionWire games simultaneously.
     */
    public fun startDsu(
        host: String,
        slot: Int = 0,
        dsuPort: Int = TvMotionProtocol.DSU_DEFAULT_PORT,
    ) {
        stop()
        val cleanHost = host.trim()
        if (cleanHost.isEmpty()) return

        running.set(true)
        dsuMode.set(true)
        dsuAcked.set(false)
        dsuEffectiveSlot.set(-1)
        wsConnected.set(false)
        dsuPacketNo.set(0)
        dsuPortRef.set(dsuPort.coerceIn(1, 65535))
        dsuGamepadRef.set(TvMotionProtocol.DsuGamepadState(slot = slot.coerceIn(0, 3), connected = true))

        val socket = runCatching {
            DatagramSocket().apply { soTimeout = 1_000 }
        }.getOrNull()
        udpSocket = socket
        udpExecutor.execute {
            targetAddress.set(runCatching { InetAddress.getByName(cleanHost) }.getOrNull())
        }

        listenerRef.get()?.onWebSocketStateChanged(connected = false, note = "等待电视响应…")
        listenerRef.get()?.onRoleChanged(role = null, label = "连接中…")

        if (socket != null) {
            val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = newScope
            dsuAckJob = newScope.launch {
                runDsuAckReceiveLoop(socket)
            }
        }

        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "tv_motion.dsu_start",
                mapOf(
                    "host" to cleanHost,
                    "dsu_port" to dsuPort,
                    "slot" to slot.coerceIn(0, 3),
                    "device_id" to deviceUuid.toString().uppercase(),
                ),
            )
        }
    }

    public fun setDsuSlot(slot: Int) {
        val clamped = slot.coerceIn(0, 3)
        val updated = dsuGamepadRef.updateAndGet { it.copy(slot = clamped) }
        if (running.get() && dsuMode.get()) {
            sendDsuFrameNow(updated, lastSampleRef.get(), clockMs() * 1_000L)
            if (dsuAcked.get()) {
                dsuEffectiveSlot.set(clamped)
                listenerRef.get()?.onRoleChanged(
                    role = TvMotionProtocol.AssignedRole.RACKET,
                    label = "${clamped + 1}P在线",
                )
            }
        }
    }

    private fun runDsuAckReceiveLoop(socket: DatagramSocket) {
        val buf = ByteArray(512)
        val pkt = DatagramPacket(buf, buf.size)
        var lastAckMs = 0L
        while (running.get() && dsuMode.get() && !socket.isClosed) {
            try {
                socket.receive(pkt)
                val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                val ackSlot = parseDsuAckSlot(text)
                if (ackSlot != null) {
                    lastAckMs = clockMs()
                    val wasAcked = dsuAcked.getAndSet(true)
                    val prevSlot = dsuEffectiveSlot.getAndSet(ackSlot)
                    if (!wasAcked) {
                        listenerRef.get()?.onWebSocketStateChanged(connected = true, note = "")
                    }
                    if (!wasAcked || prevSlot != ackSlot) {
                        listenerRef.get()?.onRoleChanged(
                            role = TvMotionProtocol.AssignedRole.RACKET,
                            label = "${ackSlot + 1}P在线",
                        )
                    }
                }
            } catch (_: java.net.SocketTimeoutException) {
                if (dsuAcked.get() && lastAckMs > 0L && clockMs() - lastAckMs > 3_500L) {
                    dsuAcked.set(false)
                    dsuEffectiveSlot.set(-1)
                    listenerRef.get()?.onWebSocketStateChanged(connected = false, note = "等待电视响应…")
                    listenerRef.get()?.onRoleChanged(role = null, label = "等待电视响应…")
                }
            } catch (_: Throwable) {
                break
            }
        }
    }

    private fun parseDsuAckSlot(json: String): Int? {
        if (!json.contains("\"dsu_ack\"")) return null
        val match = Regex("\"slot\"\\s*:\\s*(\\d+)").find(json) ?: return null
        return match.groupValues[1].toIntOrNull()?.coerceIn(0, 3)
    }

    public fun setDsuButton(button: TvMotionProtocol.DsuButton, pressed: Boolean) {
        val updated = dsuGamepadRef.updateAndGet { it.withButton(button, pressed) }
        if (running.get() && dsuMode.get()) {
            sendDsuFrameNow(updated, lastSampleRef.get(), clockMs() * 1_000L)
        }
    }

    public fun sendDsuSample(sample: TvMotionProtocol.Sample, timestampUs: Long) {
        lastSampleRef.set(sample)
        if (!running.get() || !dsuMode.get()) return
        sendDsuFrameNow(dsuGamepadRef.get(), sample, timestampUs)
    }

    private fun sendDsuFrameNow(
        gamepad: TvMotionProtocol.DsuGamepadState,
        sample: TvMotionProtocol.Sample,
        timestampUs: Long,
    ) {
        val socket = udpSocket ?: return
        val port = dsuPortRef.get()
        val pktNo = dsuPacketNo.getAndIncrement().toLong() and 0xFFFFFFFFL
        val packet = TvMotionProtocol.packDsuDataPacket(
            serverId = dsuServerId,
            packetNumber = pktNo,
            mac6Bytes = dsuMacBytes,
            gamepad = gamepad,
            sample = sample,
            timestampUs = timestampUs,
        )
        udpExecutor.execute {
            val addr = targetAddress.get() ?: return@execute
            runCatching {
                socket.send(DatagramPacket(packet, packet.size, addr, port))
            }
        }
    }

    public fun sendSample(sample: TvMotionProtocol.Sample) {
        if (!running.get()) return
        val frame = TvMotionProtocol.packBinaryFrame(
            seq = seq.getAndIncrement() and 0xFFFF,
            sample = sample,
            buttonsMask = buttonsMask.get(),
            deviceUuid = deviceUuid,
        )
        val socket = udpSocket ?: return
        val port = activeUdpPort.get()
        udpExecutor.execute {
            val addr = targetAddress.get() ?: return@execute
            runCatching {
                socket.send(DatagramPacket(frame, frame.size, addr, port))
            }
        }
    }

    public fun sendButton(
        button: TvMotionProtocol.Button,
        action: TvMotionProtocol.ButtonAction,
    ) {
        val nextMask = buttonsMask.updateAndGet { prev ->
            TvMotionProtocol.updateButtonsMask(prev, button, action)
        }
        if (!running.get()) return
        val json = TvMotionProtocol.encodeButtonJson(
            deviceUuid = deviceUuid,
            button = button,
            action = action,
            timestampMs = clockMs(),
        )
        if (wsConnected.get()) {
            wsOutbound?.trySend(json)
        } else {
            val bytes = json.toByteArray(Charsets.UTF_8)
            val socket = udpSocket
            val port = activeUdpPort.get()
            if (socket != null) {
                udpExecutor.execute {
                    val addr = targetAddress.get() ?: return@execute
                    runCatching {
                        socket.send(DatagramPacket(bytes, bytes.size, addr, port))
                    }
                }
            }
        }
        if (AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "tv_motion.button",
                mapOf("button" to button.wireName, "action" to action.wireName, "mask" to nextMask),
            )
        }
    }

    public fun stop() {
        val wasDsu = dsuMode.getAndSet(false)
        val wasRunning = running.getAndSet(false)
        if (wasRunning && wasDsu) {
            val released = dsuGamepadRef.get().released().copy(connected = false)
            dsuGamepadRef.set(released)
            val socket = udpSocket
            val addr = targetAddress.get()
            val port = dsuPortRef.get()
            if (socket != null && addr != null) {
                val pktNo = dsuPacketNo.getAndIncrement().toLong() and 0xFFFFFFFFL
                val finalPkt = TvMotionProtocol.packDsuDataPacket(
                    serverId = dsuServerId,
                    packetNumber = pktNo,
                    mac6Bytes = dsuMacBytes,
                    gamepad = released,
                    sample = lastSampleRef.get(),
                    timestampUs = clockMs() * 1_000L,
                )
                udpExecutor.execute {
                    runCatching { socket.send(DatagramPacket(finalPkt, finalPkt.size, addr, port)) }
                    runCatching { socket.close() }
                }
            } else {
                runCatching { socket?.close() }
            }
            udpSocket = null
        } else {
            runCatching { udpSocket?.close() }
            udpSocket = null
        }
        dsuAcked.set(false)
        dsuEffectiveSlot.set(-1)
        dsuAckJob?.cancel()
        dsuAckJob = null
        wsConnected.set(false)
        wsLoopJob?.cancel()
        wsLoopJob = null
        wsOutbound?.close()
        wsOutbound = null
        scope?.cancel()
        scope = null
        runCatching { httpClient?.close() }
        httpClient = null
        targetAddress.set(null)
        buttonsMask.set(0)
        dsuGamepadRef.updateAndGet { it.released().copy(connected = true) }

        if (wasRunning && AdbTelemetry.isEnabled()) {
            AdbTelemetry.record(
                "tv_motion.stop",
                mapOf("device_id" to deviceUuid.toString().uppercase()),
            )
        }
    }

    /** Stops streaming and shuts down the background UDP executor thread cleanly. */
    public fun destroy() {
        stop()
        udpExecutor.shutdown()
    }

    private suspend fun runWebSocketSession(
        session: WebSocketSession,
        host: String,
        deviceName: String,
        outbound: Channel<String>,
    ) {
        wsConnected.set(true)
        listenerRef.get()?.onWebSocketStateChanged(
            connected = true,
            note = "已连接 GameOnTV · 挥动手机即可加入游戏",
        )
        session.send(
            TvMotionProtocol.encodeHelloJson(
                deviceUuid = deviceUuid,
                name = deviceName,
                sampleRateHz = TvMotionProtocol.DEFAULT_SAMPLE_RATE_HZ,
            ),
        )

        val writerJob = scope?.launch {
            for (msg in outbound) {
                if (!isActive || !running.get()) break
                session.send(msg)
            }
        }
        val pingJob = scope?.launch {
            while (isActive && running.get()) {
                delay(2_000L)
                runCatching {
                    session.send(TvMotionProtocol.encodePingJson(clockMs()))
                }
            }
        }

        try {
            for (frame in session.incoming) {
                if (!running.get()) break
                if (frame is Frame.Text) {
                    handleServerText(frame.readText(), host)
                }
            }
        } finally {
            writerJob?.cancel()
            pingJob?.cancel()
            wsConnected.set(false)
        }
    }

    private fun handleServerText(text: String, host: String) {
        when (val msg = TvMotionProtocol.decodeServerMessage(text)) {
            is TvMotionProtocol.ServerMessage.Welcome -> {
                activeUdpPort.set(msg.udpPort)
                listenerRef.get()?.onWebSocketStateChanged(
                    connected = true,
                    note = "已握手 GameOnTV（WS + UDP 100Hz）",
                )
                listenerRef.get()?.onRoleChanged(
                    role = msg.assignedRole,
                    label = msg.assignedRole?.localizedLabel ?: "已连接待命 · 挥拍加入",
                )
                if (AdbTelemetry.isEnabled()) {
                    AdbTelemetry.record(
                        "tv_motion.welcome",
                        mapOf(
                            "host" to host,
                            "udp_port" to msg.udpPort,
                            "role" to (msg.assignedRole?.wireName ?: "none"),
                        ),
                    )
                }
            }
            is TvMotionProtocol.ServerMessage.Role -> {
                listenerRef.get()?.onRoleChanged(
                    role = msg.role,
                    label = msg.role?.localizedLabel ?: msg.label,
                )
                if (AdbTelemetry.isEnabled()) {
                    AdbTelemetry.record(
                        "tv_motion.role",
                        mapOf("role" to (msg.role?.wireName ?: "none"), "label" to msg.label),
                    )
                }
            }
            is TvMotionProtocol.ServerMessage.Pong -> {
                val rtt = (clockMs() - msg.clientTimeMs).coerceAtLeast(0L).toInt()
                listenerRef.get()?.onRttMeasured(rtt)
            }
            null -> Unit
        }
    }
}
