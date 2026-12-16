// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import android.content.SharedPreferences
import com.phonedsh.bot.devicebot.DeviceBotBinder
import com.phonedsh.bot.devicebot.DeviceBotConnectionGate
import com.phonedsh.bot.devicebot.DeviceBotHost
import com.phonedsh.bot.devicebot.DeviceBotKey
import com.phonedsh.bot.devicebot.DeviceBotMapStorage
import com.phonedsh.bot.devicebot.DeviceBotMapStore
import com.phonedsh.bot.devicebot.DeviceBotOutcome
import com.phonedsh.bot.devicebot.DeviceBotRequest
import com.phonedsh.bot.devicebot.DeviceBotRetryPolicy
import com.phonedsh.bot.devicebot.DeviceBotText
import org.json.JSONObject

/**
 * `SharedPreferences`-backed [DeviceBotMapStorage] that serializes each map as
 * one JSON object and preserves foreign non-string entries unchanged across writes.
 */
public class SharedPreferencesDeviceBotMapStorage(
    private val preferences: SharedPreferences,
) : DeviceBotMapStorage {
    private val cache = HashMap<String, Map<String, Any?>>()

    @Synchronized
    override fun readRaw(name: String): Map<String, Any?> {
        cache[name]?.let { return it }
        val raw = preferences.getString(name, null)
        if (raw == null) {
            cache[name] = emptyMap()
            return emptyMap()
        }
        val obj = runCatching { JSONObject(raw) }.getOrNull()
        if (obj == null) {
            cache[name] = emptyMap()
            return emptyMap()
        }
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.opt(key)
            out[key] = if (value === JSONObject.NULL) null else value
        }
        val snapshot = java.util.Collections.unmodifiableMap(out)
        cache[name] = snapshot
        return snapshot
    }

    @Synchronized
    override fun writeRaw(name: String, values: Map<String, Any?>) {
        val obj = JSONObject()
        val copy = LinkedHashMap<String, Any?>(values.size)
        for ((key, value) in values) {
            obj.put(key, value ?: JSONObject.NULL)
            copy[key] = value
        }
        preferences.edit().putString(name, obj.toString()).apply()
        cache[name] = java.util.Collections.unmodifiableMap(copy)
    }
}

/**
 * Android DeviceBot registry (`spec/device/v1/device-bot.md`):
 * coordinates [DeviceBotMapStore], [DeviceBotBinder], and [DeviceBotConnectionGate]
 * for Link devices and TonoLink boards.
 */
public class AndroidDeviceBotRegistry(
    private val store: DeviceBotMapStore,
    host: DeviceBotHost,
    retry: DeviceBotRetryPolicy = DeviceBotRetryPolicy(),
    nowMillis: () -> Long = { System.currentTimeMillis() },
    private val onDeviceBotCreated: (String) -> Unit = {},
) {
    private val binder = DeviceBotBinder(
        store = store,
        host = host,
        retry = retry,
        nowMillis = nowMillis,
    )
    private val gate = DeviceBotConnectionGate()
    private val connectedBoardsLock = Any()
    private val _connectedBoardNames = LinkedHashSet<String>()

    /** Snapshot of currently connected Xiaozhi Link / TonoLink BLE board names. */
    public val connectedBoardNames: Set<String>
        get() = synchronized(connectedBoardsLock) { LinkedHashSet(_connectedBoardNames) }

    public fun setConnectedBoardNames(names: Set<String>) {
        val cleaned = names.mapNotNull { it.trim().ifEmpty { null } }
        synchronized(connectedBoardsLock) {
            _connectedBoardNames.clear()
            _connectedBoardNames.addAll(cleaned)
        }
    }

    public fun markBoardConnected(bleName: String) {
        val trimmed = bleName.trim()
        if (trimmed.isEmpty()) return
        synchronized(connectedBoardsLock) {
            _connectedBoardNames.add(trimmed)
        }
    }

    public fun markBoardDisconnected(bleName: String) {
        val trimmed = bleName.trim()
        if (trimmed.isEmpty()) return
        synchronized(connectedBoardsLock) {
            _connectedBoardNames.removeAll { it.equals(trimmed, ignoreCase = true) }
        }
        DeviceBotKey.tonolink(trimmed)?.let { gate.markDisconnected(it) }
    }

    public fun botId(forDevice: String): String? = store.bindings[forDevice.lowercase()]

    public fun keys(forBot: String): List<String> =
        store.bindings.filterValues { it == forBot }.keys.sorted()

    public fun deviceId(forBot: String): String? {
        val all = keys(forBot)
        return all.firstOrNull { ':' !in it } ?: all.firstOrNull()
    }

    /** Idempotently creates or returns the dedicated Bot for a Xiaozhi Link / TonoLink board. */
    public suspend fun ensureBoard(bleName: String): String? {
        val key = DeviceBotKey.tonolink(bleName) ?: return null
        val request = DeviceBotRequest(
            key = key,
            rawName = DeviceBotText.boardName(bleName),
            description = DeviceBotText.BOARD_DESCRIPTION,
        )
        run(request, trackConnection = false)
        return store.bindings[key]
    }

    /** Bot id bound to a specific Xiaozhi Link / TonoLink board BLE name, if any. */
    public fun tonoLinkBotId(forBoardName: String): String? {
        val key = DeviceBotKey.tonolink(forBoardName) ?: return null
        return store.bindings[key]
    }

    /** All distinct Bot ids bound to Xiaozhi Link / TonoLink boards (`tonolink:*` / `xiaozhi:*`). */
    public fun allTonoLinkBotIds(): List<String> =
        store.bindings.entries
            .filter { (key, _) ->
                key.startsWith(DeviceBotKey.LEGACY_TONOLINK_PREFIX) || key.startsWith("xiaozhi:")
            }
            .sortedBy { it.key }
            .map { it.value }
            .distinct()

    /** True when [botId] is bound to any Xiaozhi Link / TonoLink board key. */
    public fun isTonoLinkBot(botId: String): Boolean =
        keys(botId).any {
            it.startsWith(DeviceBotKey.LEGACY_TONOLINK_PREFIX) || it.startsWith("xiaozhi:")
        }

    /** Returns the TonoLink board BLE name bound to [forBot], if any. */
    public fun tonoLinkBoardName(forBot: String): String? =
        keys(forBot).firstNotNullOfOrNull { DeviceBotKey.tonolinkName(it) }

    /**
     * Removes the persisted binding and pending intent for a single device [key] without
     * affecting sibling devices' Bots. Returns the previously bound Bot id, if any.
     */
    public fun unbindDeviceKey(key: String): String? {
        val normalized = key.trim().lowercase()
        val targetKey = when {
            normalized in store.bindings || normalized in store.intents -> normalized
            key in store.bindings || key in store.intents -> key
            else -> return null
        }
        val boundBot = store.bindings[targetKey]
        val keysToRemove = LinkedHashSet<String>()
        keysToRemove.add(targetKey)
        if (boundBot != null) {
            if (DeviceBotKey.metalioDeviceId(targetKey) != null &&
                store.bindings[DeviceBotKey.METALIO] == boundBot
            ) {
                keysToRemove.add(DeviceBotKey.METALIO)
            }
            if (DeviceBotKey.androidTvDeviceId(targetKey) != null &&
                store.bindings[DeviceBotKey.ANDROID_TV] == boundBot
            ) {
                keysToRemove.add(DeviceBotKey.ANDROID_TV)
            }
            DeviceBotKey.tonolinkName(targetKey)?.let { boardName ->
                markBoardDisconnected(boardName)
                store.bindings.entries
                    .filter { (k, v) -> v == boundBot && ':' !in k }
                    .forEach { keysToRemove.add(it.key) }
            }
        }
        val nextBindings = store.bindings.filterKeys { it !in keysToRemove }
        val nextIntents = store.intents.filterKeys { it !in keysToRemove }
        store.write(nextBindings, nextIntents)
        keysToRemove.forEach {
            gate.markDisconnected(it)
            // device-skills.md §5: a forgotten device's skills leave with it.
            com.phonedsh.bot.deviceskills.DeviceSkillCache.shared.remove(it)
        }
        return boundBot
    }

    /** Removes every persisted binding and pending intent pointing at [botId], and clears the connection gate. */
    public fun unbindBot(botId: String) {
        val matchedKeys = keys(botId)
        if (matchedKeys.isEmpty()) return
        val nextBindings = store.bindings.filterValues { it != botId }
        val nextIntents = store.intents.filterKeys { it !in matchedKeys }
        store.write(nextBindings, nextIntents)
        matchedKeys.forEach { key ->
            gate.markDisconnected(key)
            DeviceBotKey.tonolinkName(key)?.let { markBoardDisconnected(it) }
        }
    }

    public fun pruneDisconnected(activeKeys: Set<String>) {
        gate.pruneDisconnected(activeKeys)
    }

    public fun markDisconnected(key: String) {
        gate.markDisconnected(key)
    }

    /** Automatic trigger when a Link device passes identity and returns `tools/list`. */
    public suspend fun ensureLink(
        deviceId: String,
        deviceName: String,
        linkTools: List<String>,
        isTonoLinkBoard: Boolean = false,
    ): DeviceBotOutcome? {
        val key = DeviceBotKey.link(deviceId) ?: return null
        val boardAlias = if (isTonoLinkBoard) DeviceBotKey.tonolink(deviceName) else null
        val request = if (isTonoLinkBoard) {
            DeviceBotRequest(
                key = key,
                rawName = DeviceBotText.boardName(deviceName),
                description = DeviceBotText.BOARD_DESCRIPTION,
                alias = boardAlias,
            )
        } else {
            DeviceBotRequest(
                key = key,
                rawName = deviceName,
                description = DeviceBotText.linkDescription(linkTools),
            )
        }
        val outcome = run(request, trackConnection = true, notifyCreated = false)
        if (isTonoLinkBoard && boardAlias != null) {
            val resolvedBotId = when (outcome) {
                is DeviceBotOutcome.Created -> outcome.bot
                is DeviceBotOutcome.Bound -> outcome.bot
                is DeviceBotOutcome.Existing -> outcome.bot
                else -> store.bindings[key]
            }
            if (resolvedBotId != null && store.bindings[boardAlias] == null) {
                store.write(store.bindings + (boardAlias to resolvedBotId), store.intents)
            }
        }
        if (outcome is DeviceBotOutcome.Created) {
            onDeviceBotCreated(outcome.bot)
        }
        return outcome
    }

    // MARK: Android TV / LAN ADB Device Bot (1 TV <-> 1 Dedicated Bot)

    /** Bot id bound to a specific Android TV [deviceId], if any. */
    public fun androidTvBotId(deviceId: String): String? {
        val key = DeviceBotKey.androidTv(deviceId) ?: return null
        return store.bindings[key]
    }

    /** Legacy/convenience lookup: Bot id bound to `adb:tv` or the first scoped Android TV. */
    public fun androidTvBotId(): String? =
        store.bindings[DeviceBotKey.ANDROID_TV] ?: allAndroidTvBotIds().firstOrNull()

    /** All distinct Bot ids bound to any Android TV (`adb:tv` / `adb:tv:*`) key. */
    public fun allAndroidTvBotIds(): List<String> =
        store.bindings.entries
            .filter { (key, _) -> DeviceBotKey.isAndroidTvKey(key) }
            .sortedBy { it.key }
            .map { it.value }
            .distinct()

    /** Android TV / LAN ADB Device Bot: true when [botId] is bound to any `adb:tv` / `adb:tv:*` key. */
    public fun isAndroidTvBot(botId: String): Boolean =
        keys(botId).any { DeviceBotKey.isAndroidTvKey(it) }

    /** Returns the scoped Android TV device id bound to [forBot], if any. */
    public fun androidTvDeviceId(forBot: String): String? =
        keys(forBot).firstNotNullOfOrNull { DeviceBotKey.androidTvDeviceId(it) }

    /**
     * Idempotently creates or returns the dedicated Bot for one Android TV (`adb:tv:<deviceId>`).
     * Migrates the legacy `adb:tv` alias ONLY if no other scoped `adb:tv:*` key is already bound.
     */
    public suspend fun ensureAndroidTvBot(deviceId: String, label: String? = null): String? {
        val key = DeviceBotKey.androidTv(deviceId) ?: return null
        val hasOtherScopedKey = store.bindings.keys.any { existingKey ->
            existingKey != key && DeviceBotKey.androidTvDeviceId(existingKey) != null
        }
        val alias = if (!hasOtherScopedKey && DeviceBotKey.ANDROID_TV in store.bindings) {
            DeviceBotKey.ANDROID_TV
        } else {
            null
        }
        val request = DeviceBotRequest(
            key = key,
            rawName = DeviceBotText.androidTvName(label?.takeIf { it.isNotBlank() } ?: deviceId),
            description = DeviceBotText.ANDROID_TV_DESCRIPTION,
            alias = alias,
        )
        run(request, trackConnection = false)
        return store.bindings[key]
    }

    /** Legacy no-arg overload: idempotently creates or returns the `adb:tv` Bot id. */
    public suspend fun ensureAndroidTvBot(): String? {
        val request = DeviceBotRequest(
            key = DeviceBotKey.ANDROID_TV,
            rawName = DeviceBotText.ANDROID_TV_RAW_NAME,
            description = DeviceBotText.ANDROID_TV_DESCRIPTION,
        )
        run(request, trackConnection = false)
        return store.bindings[DeviceBotKey.ANDROID_TV]
    }

    // MARK: Metalio E-Ink 4 Plus Device Bot (1 Device <-> 1 Dedicated Bot)

    public fun allMetalioBotIds(): List<String> =
        store.bindings.entries
            .sortedBy { it.key }
            .filter { DeviceBotKey.isMetalioKey(it.key) }
            .map { it.value }
            .distinct()

    public fun isMetalioBot(botId: String): Boolean =
        keys(botId).any { DeviceBotKey.isMetalioKey(it) }

    public fun metalioKey(botId: String): String? {
        val bound = keys(botId).filter { DeviceBotKey.isMetalioKey(it) }
        return bound.firstOrNull { it != DeviceBotKey.METALIO } ?: bound.firstOrNull()
    }

    public fun metalioDeviceId(botId: String): String? =
        keys(botId).firstNotNullOfOrNull { DeviceBotKey.metalioDeviceId(it) }

    public suspend fun ensureMetalioBot(host: String? = null, label: String? = null): String? {
        val trimmed = host?.trim().orEmpty()
        val key = if (trimmed.isNotEmpty()) DeviceBotKey.metalio(trimmed) else null
        if (key == null) {
            val request = DeviceBotRequest(
                key = DeviceBotKey.METALIO,
                rawName = DeviceBotText.METALIO_RAW_NAME,
                description = DeviceBotText.METALIO_DESCRIPTION,
            )
            run(request, trackConnection = false)
            return store.bindings[DeviceBotKey.METALIO]
        }
        val hasOtherSpecific = store.bindings.keys.any {
            it.startsWith(DeviceBotKey.METALIO_PREFIX) && it != DeviceBotKey.METALIO && it != key
        }
        val alias = if (hasOtherSpecific) null else DeviceBotKey.METALIO
        val request = DeviceBotRequest(
            key = key,
            rawName = DeviceBotText.metalioName(label),
            description = DeviceBotText.METALIO_DESCRIPTION,
            alias = alias,
        )
        run(request, trackConnection = false)
        return store.bindings[key]
    }

    private suspend fun run(
        request: DeviceBotRequest,
        trackConnection: Boolean,
        notifyCreated: Boolean = true,
    ): DeviceBotOutcome? {
        if (trackConnection && !gate.shouldHandle(request.key)) return null
        val outcome = binder.ensure(request)
        if (trackConnection) {
            gate.recordHandled(key = request.key, alias = request.alias, outcome = outcome)
        }
        if (notifyCreated && outcome is DeviceBotOutcome.Created) {
            onDeviceBotCreated(outcome.bot)
        }
        return outcome
    }
}
