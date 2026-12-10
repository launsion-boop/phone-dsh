// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import com.phonedsh.domain.connector.ble.BleLinkChannel
import com.phonedsh.domain.connector.ble.BleLinkCodec
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

public class BleLinkAdapterException(message: String) : Exception(message)

/**
 * GAP-20 core adapter: single-connection serialized GATT write queue + monotonic
 * `generation: Long` late-callback isolation driving `:domain`'s [BleLinkChannel].
 *
 * Hard safety invariants:
 *  1. At most one GATT write (CCCD descriptor or `ctl_rx` `WRITE_TYPE_DEFAULT`)
 *     is ever in flight.
 *  2. On timeout, write failure, disconnect, `onServiceChanged`, or cancel:
 *     FIRST bump [generation], clear active session/channel/inFlightWrite and
 *     cancel timers; THEN call `session.disconnect()` + `session.close()` and
 *     fail waiters (preventing synchronous re-entrancy).
 *  3. Strict single Link service + single RX/TX/Audio characteristics & properties.
 *  4. Monotonic 3s per-exchange timeout + 20s handshake deadline; `requestMtu(247)`
 *     failure degrades to MTU=23 (`writeLimit = 20`).
 *  5. Never auto-retries any exchange (notably COMMIT `0x55`).
 */
public class AndroidBleLinkAdapter(
    private val gattOps: BleLinkGattOps,
    private val scheduler: BleLinkScheduler,
    private val exchangeTimeoutMillis: Long = DEFAULT_EXCHANGE_TIMEOUT_MS,
    private val handshakeTimeoutMillis: Long = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    private val onEvent: ((ByteArray) -> Unit)? = null,
) : AndroidLinkTransport {
    private enum class Phase {
        IDLE,
        CONNECTING,
        REQUESTING_MTU,
        DISCOVERING_SERVICES,
        SUBSCRIBING_TX,
        SUBSCRIBING_AUDIO,
        NEGOTIATING_HELLO,
        READY,
    }

    private enum class WriteKind { CCCD_TX, CCCD_AUDIO, CHANNEL_SEGMENT }

    private data class InFlightWrite(
        val generation: Long,
        val kind: WriteKind,
        val token: Long,
        val requestId: Int,
    )

    private data class PendingExchange(
        val generation: Long,
        val requestId: Int,
        val deferred: CompletableDeferred<ByteArray>,
    )

    private val lock = Any()
    private val exchangeMutex = Mutex()
    private val generationCounter = AtomicLong(0L)

    private var currentGeneration: Long = 0L
    private var phase: Phase = Phase.IDLE
    private var activeSession: BleLinkGattSession? = null
    private var channel: BleLinkChannel? = null
    private var negotiatedMtu: Int = BleLinkGattSpec.FALLBACK_MTU
    private var inFlightWrite: InFlightWrite? = null
    private var handshakeTimer: BleLinkTimerHandle? = null
    private var exchangeTimer: BleLinkTimerHandle? = null
    private var pendingConnect: CompletableDeferred<BleLinkCodec.Peer>? = null
    private var pendingExchange: PendingExchange? = null
    private var currentPeer: BleLinkCodec.Peer? = null

    public val generation: Long
        get() = synchronized(lock) { currentGeneration }

    override val peer: BleLinkCodec.Peer?
        get() = synchronized(lock) { currentPeer }

    override val isConnected: Boolean
        get() = synchronized(lock) { phase == Phase.READY && activeSession != null }

    /** Connects, negotiates MTU, validates GATT layout, subscribes TX+Audio CCCDs, and runs HELLO. */
    public suspend fun connect(): BleLinkCodec.Peer {
        val connectDeferred = CompletableDeferred<BleLinkCodec.Peer>()
        val staleToClose: BleLinkGattSession?
        val gen: Long
        val callback: BleLinkGattCallback
        synchronized(lock) {
            staleToClose = detachLocked("replaced by new connect")
            gen = generationCounter.incrementAndGet()
            currentGeneration = gen
            phase = Phase.CONNECTING
            negotiatedMtu = BleLinkGattSpec.FALLBACK_MTU
            pendingConnect = connectDeferred
            handshakeTimer = scheduler.schedule(handshakeTimeoutMillis) {
                failGeneration(gen, "BLE Link handshake timeout")
            }
            callback = GenerationCallback(gen)
        }
        closeQuietly(staleToClose)

        val session = try {
            gattOps.connect(callback)
        } catch (t: Throwable) {
            failGeneration(gen, "connectGatt failed: ${t.message ?: t.javaClass.simpleName}")
            throw BleLinkAdapterException("connectGatt failed: ${t.message}")
        }
        var shouldCloseOrphan = false
        synchronized(lock) {
            if (currentGeneration == gen && phase == Phase.CONNECTING) {
                activeSession = session
            } else {
                shouldCloseOrphan = true
            }
        }
        if (shouldCloseOrphan) {
            closeQuietly(session)
        }

        return try {
            connectDeferred.await()
        } catch (ce: CancellationException) {
            failGeneration(gen, "connect cancelled")
            throw ce
        }
    }

    /** Disconnects immediately, advancing [generation] before closing the underlying GATT session. */
    public fun disconnect(reason: String = "disconnected by owner") {
        val old: BleLinkGattSession?
        val connectWaiter: CompletableDeferred<BleLinkCodec.Peer>?
        val exchangeWaiter: PendingExchange?
        synchronized(lock) {
            connectWaiter = pendingConnect
            exchangeWaiter = pendingExchange
            old = detachLocked(reason)
        }
        closeQuietly(old)
        connectWaiter?.completeExceptionally(BleLinkAdapterException(reason))
        exchangeWaiter?.deferred?.completeExceptionally(BleLinkAdapterException(reason))
    }

    /** Sends one serialized Link request and awaits its response within the monotonic 3s window. */
    override suspend fun exchange(opcode: Int, body: ByteArray): ByteArray = exchangeMutex.withLock {
        val deferred = CompletableDeferred<ByteArray>()
        var gen = 0L
        var reqId = 0
        var firstWrite: BleLinkChannel.Effect.Write? = null
        var immediateError: String? = null
        var sessionRef: BleLinkGattSession? = null

        synchronized(lock) {
            val ch = channel
            val session = activeSession
            if (phase != Phase.READY || ch == null || session == null) {
                immediateError = "BLE Link channel is not ready"
            } else if (inFlightWrite != null || pendingExchange != null) {
                immediateError = "BLE Link channel is busy"
            } else {
                gen = currentGeneration
                sessionRef = session
                val effects = ch.request(opcode, body)
                val writeEffect = effects.filterIsInstance<BleLinkChannel.Effect.Write>().singleOrNull()
                val rejectEffect = effects.filterIsInstance<BleLinkChannel.Effect.Reject>().firstOrNull()
                if (rejectEffect != null) {
                    immediateError = "BLE Link request rejected: ${rejectEffect.reason}"
                } else if (writeEffect == null) {
                    immediateError = "BLE Link channel emitted no write"
                } else {
                    reqId = writeEffect.requestId
                    firstWrite = writeEffect
                    inFlightWrite = InFlightWrite(gen, WriteKind.CHANNEL_SEGMENT, writeEffect.token, reqId)
                    pendingExchange = PendingExchange(gen, reqId, deferred)
                    exchangeTimer?.cancel()
                    exchangeTimer = scheduler.schedule(exchangeTimeoutMillis) {
                        onExchangeTimeout(gen, reqId)
                    }
                }
            }
        }

        if (immediateError != null) {
            throw BleLinkAdapterException(immediateError!!)
        }
        val write = firstWrite!!
        val ok = sessionRef!!.writeCharacteristicWithResponse(BleLinkGattSpec.RX_UUID, write.bytes)
        if (!ok) {
            failGeneration(gen, "writeCharacteristic returned false")
        }

        try {
            deferred.await()
        } catch (ce: CancellationException) {
            onExchangeCancelled(gen, reqId)
            throw ce
        }
    }

    private fun onExchangeTimeout(gen: Long, requestId: Int) {
        val effects = synchronized(lock) {
            if (currentGeneration != gen) return
            channel?.timeout(gen, requestId).orEmpty()
        }
        applyChannelEffects(gen, effects, defaultDisconnectReason = "BLE Link exchange timeout")
    }

    private fun onExchangeCancelled(gen: Long, requestId: Int) {
        val effects = synchronized(lock) {
            if (currentGeneration != gen) return
            channel?.cancel(gen, requestId).orEmpty()
        }
        applyChannelEffects(gen, effects, defaultDisconnectReason = "BLE Link exchange cancelled")
    }

    private inner class GenerationCallback(private val cbGen: Long) : BleLinkGattCallback {
        override fun onConnectionStateChange(session: BleLinkGattSession, status: Int, newState: Int) {
            var shouldRequestMtu = false
            var failReason: String? = null
            synchronized(lock) {
                if (cbGen != currentGeneration || session !== activeSession) return
                if (status == BleLinkGattSpec.GATT_SUCCESS && newState == BleLinkGattSpec.STATE_CONNECTED) {
                    if (phase == Phase.CONNECTING) {
                        phase = Phase.REQUESTING_MTU
                        shouldRequestMtu = true
                    }
                } else {
                    failReason = "GATT disconnected (status=$status, state=$newState)"
                }
            }
            if (failReason != null) {
                val effects = synchronized(lock) {
                    if (cbGen != currentGeneration) emptyList() else channel?.disconnected(cbGen).orEmpty()
                }
                if (effects.isNotEmpty()) {
                    applyChannelEffects(cbGen, effects, defaultDisconnectReason = failReason!!)
                } else {
                    failGeneration(cbGen, failReason!!)
                }
                return
            }
            if (shouldRequestMtu) {
                val requested = session.requestMtu(BleLinkGattSpec.REQUESTED_MTU)
                if (!requested) {
                    // Fallback to ATT MTU=23 and proceed directly to discoverServices.
                    proceedToDiscoverServices(cbGen, session, BleLinkGattSpec.FALLBACK_MTU)
                }
            }
        }

        override fun onMtuChanged(session: BleLinkGattSession, mtu: Int, status: Int) {
            val proceed = synchronized(lock) {
                cbGen == currentGeneration && session === activeSession && phase == Phase.REQUESTING_MTU
            }
            if (!proceed) return
            val effectiveMtu = if (status == BleLinkGattSpec.GATT_SUCCESS && mtu >= BleLinkGattSpec.FALLBACK_MTU) {
                mtu
            } else {
                BleLinkGattSpec.FALLBACK_MTU
            }
            proceedToDiscoverServices(cbGen, session, effectiveMtu)
        }

        override fun onServicesDiscovered(session: BleLinkGattSession, status: Int) {
            var shouldStartTxSub = false
            var failReason: String? = null
            synchronized(lock) {
                if (cbGen != currentGeneration || session !== activeSession || phase != Phase.DISCOVERING_SERVICES) {
                    return
                }
                if (status != BleLinkGattSpec.GATT_SUCCESS) {
                    failReason = "discoverServices failed (status=$status)"
                } else {
                    val validationError = validateLinkServices(session.services())
                    if (validationError != null) {
                        failReason = validationError
                    } else {
                        phase = Phase.SUBSCRIBING_TX
                        inFlightWrite = InFlightWrite(cbGen, WriteKind.CCCD_TX, token = 0L, requestId = 0)
                        shouldStartTxSub = true
                    }
                }
            }
            if (failReason != null) {
                failGeneration(cbGen, failReason!!)
                return
            }
            if (shouldStartTxSub) {
                subscribeCharacteristic(cbGen, session, BleLinkGattSpec.TX_UUID)
            }
        }

        override fun onDescriptorWrite(
            session: BleLinkGattSession,
            characteristicUuid: UUID,
            descriptorUuid: UUID,
            status: Int,
        ) {
            var startAudioSub = false
            var startHello = false
            var failReason: String? = null
            synchronized(lock) {
                if (cbGen != currentGeneration || session !== activeSession) return
                if (descriptorUuid != BleLinkGattSpec.CCCD_UUID) return
                val inflight = inFlightWrite ?: return
                if (inflight.generation != cbGen) return
                when {
                    phase == Phase.SUBSCRIBING_TX &&
                        inflight.kind == WriteKind.CCCD_TX &&
                        characteristicUuid == BleLinkGattSpec.TX_UUID -> {
                        inFlightWrite = null
                        if (status != BleLinkGattSpec.GATT_SUCCESS) {
                            failReason = "ctl_tx CCCD write failed (status=$status)"
                        } else {
                            phase = Phase.SUBSCRIBING_AUDIO
                            inFlightWrite = InFlightWrite(cbGen, WriteKind.CCCD_AUDIO, token = 0L, requestId = 0)
                            startAudioSub = true
                        }
                    }
                    phase == Phase.SUBSCRIBING_AUDIO &&
                        inflight.kind == WriteKind.CCCD_AUDIO &&
                        characteristicUuid == BleLinkGattSpec.AUDIO_UP_UUID -> {
                        inFlightWrite = null
                        if (status != BleLinkGattSpec.GATT_SUCCESS) {
                            failReason = "audio CCCD write failed (status=$status)"
                        } else {
                            phase = Phase.NEGOTIATING_HELLO
                            startHello = true
                        }
                    }
                    else -> return
                }
            }
            if (failReason != null) {
                failGeneration(cbGen, failReason!!)
                return
            }
            if (startAudioSub) {
                subscribeCharacteristic(cbGen, session, BleLinkGattSpec.AUDIO_UP_UUID)
                return
            }
            if (startHello) {
                startChannelHello(cbGen, session)
            }
        }

        override fun onCharacteristicWrite(
            session: BleLinkGattSession,
            characteristicUuid: UUID,
            status: Int,
        ) {
            if (characteristicUuid != BleLinkGattSpec.RX_UUID) return
            val effects = synchronized(lock) {
                if (cbGen != currentGeneration || session !== activeSession) return
                val inflight = inFlightWrite ?: return
                if (inflight.generation != cbGen || inflight.kind != WriteKind.CHANNEL_SEGMENT) return
                inFlightWrite = null
                channel?.writeComplete(
                    callbackGeneration = cbGen,
                    token = inflight.token,
                    success = status == BleLinkGattSpec.GATT_SUCCESS,
                ).orEmpty()
            }
            applyChannelEffects(cbGen, effects, defaultDisconnectReason = "ctl_rx write failed (status=$status)")
        }

        override fun onCharacteristicChanged(
            session: BleLinkGattSession,
            characteristicUuid: UUID,
            value: ByteArray,
        ) {
            // BleLinkChannel only receives ctl_tx notifications; audio notifications are separate.
            if (characteristicUuid != BleLinkGattSpec.TX_UUID) return
            val effects = synchronized(lock) {
                if (cbGen != currentGeneration || session !== activeSession) return
                channel?.receive(cbGen, value).orEmpty()
            }
            applyChannelEffects(cbGen, effects, defaultDisconnectReason = "BLE Link protocol error")
        }

        override fun onServiceChanged(session: BleLinkGattSession) {
            val isActive = synchronized(lock) {
                cbGen == currentGeneration && session === activeSession
            }
            if (isActive) {
                failGeneration(cbGen, "GATT service changed")
            }
        }
    }

    private fun proceedToDiscoverServices(gen: Long, session: BleLinkGattSession, effectiveMtu: Int) {
        val shouldDiscover = synchronized(lock) {
            if (currentGeneration != gen || session !== activeSession) return
            negotiatedMtu = effectiveMtu
            phase = Phase.DISCOVERING_SERVICES
            true
        }
        if (shouldDiscover && !session.discoverServices()) {
            failGeneration(gen, "discoverServices returned false")
        }
    }

    private fun subscribeCharacteristic(gen: Long, session: BleLinkGattSession, charUuid: UUID) {
        if (!session.setCharacteristicNotification(charUuid, true)) {
            failGeneration(gen, "setCharacteristicNotification failed for $charUuid")
            return
        }
        val started = session.writeDescriptor(
            characteristicUuid = charUuid,
            descriptorUuid = BleLinkGattSpec.CCCD_UUID,
            value = BleLinkGattSpec.ENABLE_NOTIFICATION_VALUE,
        )
        if (!started) {
            failGeneration(gen, "writeDescriptor returned false for $charUuid")
        }
    }

    private fun startChannelHello(gen: Long, session: BleLinkGattSession) {
        val effects = synchronized(lock) {
            if (currentGeneration != gen || session !== activeSession || phase != Phase.NEGOTIATING_HELLO) return
            val writeLimit = (negotiatedMtu - 3).coerceIn(
                BleLinkGattSpec.MIN_WRITE_LIMIT,
                BleLinkGattSpec.MAX_WRITE_LIMIT,
            )
            val ch = BleLinkChannel(gen, writeLimit)
            channel = ch
            val openEffects = ch.open(txSubscribed = true, audioSubscribed = true)
            val writeEffect = openEffects.filterIsInstance<BleLinkChannel.Effect.Write>().firstOrNull()
            if (writeEffect != null) {
                exchangeTimer?.cancel()
                exchangeTimer = scheduler.schedule(exchangeTimeoutMillis) {
                    onExchangeTimeout(gen, writeEffect.requestId)
                }
            }
            openEffects
        }
        applyChannelEffects(gen, effects, defaultDisconnectReason = "HELLO negotiation failed")
    }

    private fun applyChannelEffects(
        gen: Long,
        effects: List<BleLinkChannel.Effect>,
        defaultDisconnectReason: String,
    ) {
        if (effects.isEmpty()) return
        var writeToSend: Pair<BleLinkGattSession, BleLinkChannel.Effect.Write>? = null
        var readyToDeliver: Pair<CompletableDeferred<BleLinkCodec.Peer>, BleLinkCodec.Peer>? = null
        var completeToDeliver: Pair<CompletableDeferred<ByteArray>, ByteArray>? = null
        var nakToDeliver: Pair<CompletableDeferred<ByteArray>, ByteArray>? = null
        val eventsToDeliver = ArrayList<ByteArray>()
        var disconnectReason: String? = null

        synchronized(lock) {
            if (currentGeneration != gen) return
            for (effect in effects) {
                when (effect) {
                    is BleLinkChannel.Effect.Write -> {
                        val session = activeSession
                        if (session == null || inFlightWrite != null) {
                            disconnectReason = "duplicate or detached in-flight write"
                        } else {
                            inFlightWrite = InFlightWrite(gen, WriteKind.CHANNEL_SEGMENT, effect.token, effect.requestId)
                            writeToSend = session to effect
                        }
                    }
                    is BleLinkChannel.Effect.Ready -> {
                        handshakeTimer?.cancel()
                        handshakeTimer = null
                        exchangeTimer?.cancel()
                        exchangeTimer = null
                        currentPeer = effect.peer
                        phase = Phase.READY
                        val waiter = pendingConnect
                        pendingConnect = null
                        if (waiter != null) readyToDeliver = waiter to effect.peer
                    }
                    is BleLinkChannel.Effect.Complete -> {
                        val pending = pendingExchange
                        if (pending != null && pending.generation == gen && pending.requestId == effect.requestId) {
                            exchangeTimer?.cancel()
                            exchangeTimer = null
                            pendingExchange = null
                            completeToDeliver = pending.deferred to effect.body
                        }
                    }
                    is BleLinkChannel.Effect.Nak -> {
                        val pending = pendingExchange
                        if (pending != null && pending.generation == gen && pending.requestId == effect.requestId) {
                            exchangeTimer?.cancel()
                            exchangeTimer = null
                            pendingExchange = null
                            nakToDeliver = pending.deferred to effect.body
                        } else if (phase == Phase.NEGOTIATING_HELLO) {
                            disconnectReason = "HELLO NAK received"
                        }
                    }
                    is BleLinkChannel.Effect.Event -> eventsToDeliver.add(effect.body)
                    is BleLinkChannel.Effect.Reject -> {
                        if (disconnectReason == null) disconnectReason = "channel rejected: ${effect.reason}"
                    }
                    is BleLinkChannel.Effect.Unknown -> {
                        if (disconnectReason == null) disconnectReason = "outcome_unknown: $defaultDisconnectReason"
                    }
                    is BleLinkChannel.Effect.Disconnect -> {
                        if (disconnectReason == null) disconnectReason = defaultDisconnectReason
                    }
                }
            }
        }

        if (disconnectReason != null) {
            failGeneration(gen, disconnectReason!!)
            return
        }
        readyToDeliver?.let { (waiter, peerValue) -> waiter.complete(peerValue) }
        completeToDeliver?.let { (waiter, body) -> waiter.complete(body) }
        nakToDeliver?.let { (waiter, body) ->
            val code = if (body.isNotEmpty()) body[0].toInt() and 0xFF else -1
            waiter.completeExceptionally(BleLinkAdapterException("BLE Link NAK (status=$code)"))
        }
        for (eventBody in eventsToDeliver) {
            onEvent?.invoke(eventBody)
        }
        writeToSend?.let { (session, write) ->
            val ok = session.writeCharacteristicWithResponse(BleLinkGattSpec.RX_UUID, write.bytes)
            if (!ok) {
                failGeneration(gen, "writeCharacteristic returned false")
            }
        }
    }

    /**
     * Generation-fenced fail-closed teardown:
     * FIRST bumps [currentGeneration] and clears all active references + timers,
     * THEN disconnects/closes the old session and notifies pending coroutines.
     */
    private fun failGeneration(expectedGen: Long, reason: String) {
        val oldSession: BleLinkGattSession?
        val connectWaiter: CompletableDeferred<BleLinkCodec.Peer>?
        val exchangeWaiter: PendingExchange?
        synchronized(lock) {
            if (currentGeneration != expectedGen) return
            connectWaiter = pendingConnect
            exchangeWaiter = pendingExchange
            oldSession = detachLocked(reason)
        }
        closeQuietly(oldSession)
        connectWaiter?.completeExceptionally(BleLinkAdapterException(reason))
        exchangeWaiter?.deferred?.completeExceptionally(BleLinkAdapterException(reason))
    }

    private fun detachLocked(reason: String): BleLinkGattSession? {
        generationCounter.incrementAndGet().also { currentGeneration = it }
        val old = activeSession
        activeSession = null
        channel = null
        currentPeer = null
        inFlightWrite = null
        phase = Phase.IDLE
        handshakeTimer?.cancel()
        handshakeTimer = null
        exchangeTimer?.cancel()
        exchangeTimer = null
        pendingConnect = null
        pendingExchange = null
        return old
    }

    private fun closeQuietly(session: BleLinkGattSession?) {
        if (session == null) return
        runCatching { session.disconnect() }
        runCatching { session.close() }
    }

    public companion object {
        public const val DEFAULT_EXCHANGE_TIMEOUT_MS: Long = 3_000L
        public const val DEFAULT_HANDSHAKE_TIMEOUT_MS: Long = 20_000L

        /**
         * Validates that the peripheral exposes **exactly one** Link service containing
         * **exactly one** RX (`PROPERTY_WRITE`), **exactly one** TX (`PROPERTY_NOTIFY` + CCCD),
         * and **exactly one** Audio (`PROPERTY_NOTIFY` + CCCD).
         */
        public fun validateLinkServices(services: List<BleLinkGattServiceInfo>): String? {
            val linkServices = services.filter { it.uuid == BleLinkGattSpec.SERVICE_UUID }
            if (linkServices.size != 1) {
                return "expected exactly 1 Link service, found ${linkServices.size}"
            }
            val chars = linkServices.first().characteristics
            val rx = chars.filter { it.uuid == BleLinkGattSpec.RX_UUID }
            val tx = chars.filter { it.uuid == BleLinkGattSpec.TX_UUID }
            val audio = chars.filter { it.uuid == BleLinkGattSpec.AUDIO_UP_UUID }
            if (rx.size != 1 || (rx.first().properties and BleLinkGattSpec.PROPERTY_WRITE) == 0) {
                return "Link RX characteristic missing, duplicated, or not writable"
            }
            if (tx.size != 1 || (tx.first().properties and BleLinkGattSpec.PROPERTY_NOTIFY) == 0 || !tx.first().hasCccd) {
                return "Link TX characteristic missing, duplicated, or lacks notify/CCCD"
            }
            if (audio.size != 1 || (audio.first().properties and BleLinkGattSpec.PROPERTY_NOTIFY) == 0 || !audio.first().hasCccd) {
                return "Link Audio characteristic missing, duplicated, or lacks notify/CCCD"
            }
            return null
        }
    }
}
