// SPDX-License-Identifier: MIT
package com.phonedsh.bot.devicebot

import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Persistence seam for the two device-Bot maps (`deviceBots.v1` and
 * `deviceBots.intents.v1`). Non-string foreign entries must survive round-trips
 * unchanged so older or newer builds never drop each other's fields.
 */
public interface DeviceBotMapStorage {
    public fun readRaw(name: String): Map<String, Any?>

    public fun writeRaw(name: String, values: Map<String, Any?>)
}

/** Thread-safe in-memory storage for host JVM tests and ephemeral registries. */
public class InMemoryDeviceBotMapStorage : DeviceBotMapStorage {
    private val tables = HashMap<String, Map<String, Any?>>()

    @Synchronized
    override fun readRaw(name: String): Map<String, Any?> = tables[name]?.toMap() ?: emptyMap()

    @Synchronized
    override fun writeRaw(name: String, values: Map<String, Any?>) {
        tables[name] = LinkedHashMap(values)
    }
}

/**
 * `device-bot-v1` §2: persisted `deviceBots.v1` (key -> Bot ID) and
 * `deviceBots.intents.v1` (key -> creation ID). Preserves foreign non-string entries.
 */
public class DeviceBotMapStore(
    private val storage: DeviceBotMapStorage = InMemoryDeviceBotMapStorage(),
) {
    public val bindings: Map<String, String>
        get() = strings(BINDINGS_KEY)

    public val intents: Map<String, String>
        get() = strings(INTENTS_KEY)

    public fun write(bindings: Map<String, String>, intents: Map<String, String>) {
        put(BINDINGS_KEY, bindings)
        put(INTENTS_KEY, intents)
    }

    private fun strings(name: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((k, v) in storage.readRaw(name)) {
            if (v is String) result[k] = v
        }
        return result
    }

    private fun put(name: String, strings: Map<String, String>) {
        val merged = LinkedHashMap<String, Any?>()
        for ((k, v) in storage.readRaw(name)) {
            if (v !is String) merged[k] = v
        }
        for ((k, v) in strings) {
            merged[k] = v
        }
        storage.writeRaw(name, merged)
    }

    public companion object {
        public const val BINDINGS_KEY: String = "deviceBots.v1"
        public const val INTENTS_KEY: String = "deviceBots.intents.v1"
    }
}

public data class DeviceBotRosterEntry(
    public val id: String,
    public val name: String,
)

/** Host seam for the Bot roster, durable `teammate.created` rows, and audited creation. */
public interface DeviceBotHost {
    public suspend fun roster(): List<DeviceBotRosterEntry>

    public suspend fun createdBots(): Map<String, String>

    public suspend fun createDeviceBot(
        name: String,
        description: String,
        key: String,
        creationId: String,
    ): String
}

public data class DeviceBotRequest(
    public val key: String,
    public val rawName: String,
    public val description: String,
    public val alias: String? = null,
)

public sealed interface DeviceBotOutcome {
    public data class Existing(public val bot: String) : DeviceBotOutcome

    public data class Bound(public val bot: String) : DeviceBotOutcome

    public data class Created(public val bot: String) : DeviceBotOutcome

    public data class Failed(public val reason: String) : DeviceBotOutcome

    public data object Busy : DeviceBotOutcome

    public data class BackingOff(public val retryAfterSeconds: Double) : DeviceBotOutcome
}

/**
 * Per-connection edge gate so deleting a Bot does not cause automatic
 * resurrection while the device remains connected; disconnecting clears the
 * key so the next genuine reconnect creates again.
 */
public class DeviceBotConnectionGate {
    private val handled: LinkedHashSet<String> = LinkedHashSet()

    public val handledKeys: Set<String>
        get() = handled.toSet()

    public fun pruneDisconnected(keeping: Set<String>) {
        handled.retainAll(keeping)
    }

    public fun shouldHandle(key: String): Boolean = key !in handled

    public fun recordHandled(key: String, alias: String? = null, outcome: DeviceBotOutcome) {
        when (outcome) {
            is DeviceBotOutcome.Existing,
            is DeviceBotOutcome.Bound,
            is DeviceBotOutcome.Created,
            -> {
                handled.add(key)
                if (alias != null) handled.add(alias)
            }
            is DeviceBotOutcome.Failed,
            is DeviceBotOutcome.Busy,
            is DeviceBotOutcome.BackingOff,
            -> Unit
        }
    }

    public fun markDisconnected(key: String) {
        handled.remove(key)
    }
}

/** `device-bot.md` §6 retry policy: `min(base * 2^(n-1), cap)`, stops after [maxFailures]. */
public data class DeviceBotRetryPolicy(
    public val baseSeconds: Double = 6.0,
    public val capSeconds: Double = 300.0,
    public val maxFailures: Int = 8,
) {
    public fun delay(afterFailures: Int): Double =
        min(capSeconds, baseSeconds * 2.0.pow(maxOf(0, afterFailures - 1)))
}

/** `device-bot.md` §6 atomic creation: Bot and `teammate.created` audit row exist together or neither. */
public object DeviceBotCreation {
    public suspend fun createAtomically(
        create: suspend () -> String,
        audit: suspend (String) -> Unit,
        discard: suspend (String) -> Unit,
    ): String {
        val bot = create()
        try {
            audit(bot)
        } catch (error: Throwable) {
            runCatching { discard(bot) }
            throw error
        }
        return bot
    }
}

/**
 * Coroutine-safe single-key serialized binder implementing `device-bot-v1` §6.
 * [nowMillis] supplies monotonic or clock milliseconds for backoff calculations.
 */
public class DeviceBotBinder(
    private val store: DeviceBotMapStore,
    private val host: DeviceBotHost,
    private val retry: DeviceBotRetryPolicy = DeviceBotRetryPolicy(),
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val makeCreationId: () -> String = { UUID.randomUUID().toString().lowercase() },
) {
    private data class FailureRecord(val count: Int, val nextAttemptMillis: Long)

    private val mutex = Mutex()
    private val inFlight = HashSet<String>()
    private val failures = HashMap<String, FailureRecord>()

    public suspend fun ensure(request: DeviceBotRequest): DeviceBotOutcome {
        val key = request.key
        val earlyReturn = mutex.withLock {
            if (!inFlight.add(key)) return@withLock DeviceBotOutcome.Busy
            val failed = failures[key]
            if (failed != null) {
                if (failed.count >= retry.maxFailures) {
                    inFlight.remove(key)
                    return@withLock DeviceBotOutcome.Failed(
                        "gave up after ${failed.count} failed creations; restart the app to retry",
                    )
                }
                val waitMs = failed.nextAttemptMillis - nowMillis()
                if (waitMs > 0L) {
                    inFlight.remove(key)
                    return@withLock DeviceBotOutcome.BackingOff(waitMs / 1000.0)
                }
            }
            null
        }
        if (earlyReturn != null) return earlyReturn

        try {
            val roster = try {
                host.roster()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return DeviceBotOutcome.Failed("roster unavailable: $e")
            }

            val live = roster.mapTo(HashSet()) { it.id }
            val fastBound = mutex.withLock { store.bindings[key] }
            if (fastBound != null && fastBound in live) {
                return DeviceBotOutcome.Existing(fastBound)
            }

            val hasIntent = mutex.withLock { store.intents[key] != null }
            val created = if (hasIntent) {
                try {
                    host.createdBots()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    return DeviceBotOutcome.Failed("created events unavailable: $e")
                }
            } else {
                emptyMap()
            }

            val decision = mutex.withLock {
                val currentBindings = store.bindings
                val currentIntents = store.intents
                val state = DeviceBotState(
                    bindings = currentBindings,
                    intents = currentIntents,
                    roster = live,
                    created = created,
                )
                val decided = DeviceBotBinding.decide(
                    state = state,
                    key = key,
                    newCreationId = makeCreationId(),
                    alias = request.alias,
                )
                if (decided.state.bindings != currentBindings || decided.state.intents != currentIntents) {
                    store.write(decided.state.bindings, decided.state.intents)
                }
                decided
            }

            return when (val action = decision.action) {
                is DeviceBotAction.None -> DeviceBotOutcome.Existing(decision.state.bindings[key].orEmpty())
                is DeviceBotAction.Bind -> DeviceBotOutcome.Bound(action.bot)
                is DeviceBotAction.Create -> {
                    val botName = DeviceBotText.name(request.rawName, roster.map { it.name })
                    try {
                        val bot = host.createDeviceBot(
                            name = botName,
                            description = request.description,
                            key = key,
                            creationId = action.creationId,
                        )
                        mutex.withLock {
                            val after = DeviceBotBinding.complete(
                                DeviceBotState(bindings = store.bindings, intents = store.intents),
                                key = key,
                                bot = bot,
                            )
                            store.write(after.bindings, after.intents)
                            failures.remove(key)
                        }
                        DeviceBotOutcome.Created(bot)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val count = mutex.withLock {
                            val nextCount = (failures[key]?.count ?: 0) + 1
                            val delayMs = (retry.delay(nextCount) * 1000.0).toLong()
                            failures[key] = FailureRecord(nextCount, nowMillis() + delayMs)
                            nextCount
                        }
                        DeviceBotOutcome.Failed("create failed ($count/${retry.maxFailures}): $e")
                    }
                }
            }
        } finally {
            mutex.withLock { inFlight.remove(key) }
        }
    }
}
