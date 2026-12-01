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
    @Synchronized
    override fun readRaw(name: String): Map<String, Any?> {
        val raw = preferences.getString(name, null) ?: return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = LinkedHashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = obj.opt(key)
            out[key] = if (value === JSONObject.NULL) null else value
        }
        return out
    }

    @Synchronized
    override fun writeRaw(name: String, values: Map<String, Any?>) {
        val obj = JSONObject()
        for ((key, value) in values) {
            obj.put(key, value ?: JSONObject.NULL)
        }
        preferences.edit().putString(name, obj.toString()).commit()
    }
}

/**
 * Android DeviceBot registry (`spec/device/v1/device-bot.md`):
 * coordinates [DeviceBotMapStore], [DeviceBotBinder], and [DeviceBotConnectionGate]
 * for Link devices, standard GATT peripherals, and TonoLink boards.
 */
public class AndroidDeviceBotRegistry(
    private val store: DeviceBotMapStore,
    host: DeviceBotHost,
    retry: DeviceBotRetryPolicy = DeviceBotRetryPolicy(),
    nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val binder = DeviceBotBinder(
        store = store,
        host = host,
        retry = retry,
        nowMillis = nowMillis,
    )
    private val gate = DeviceBotConnectionGate()

    public fun botId(forDevice: String): String? = store.bindings[forDevice.lowercase()]

    public fun keys(forBot: String): List<String> =
        store.bindings.filterValues { it == forBot }.keys.sorted()

    public fun deviceId(forBot: String): String? {
        val all = keys(forBot)
        return all.firstOrNull { ':' !in it } ?: all.firstOrNull()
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
        val request = if (isTonoLinkBoard) {
            DeviceBotRequest(
                key = key,
                rawName = DeviceBotText.BOARD_NAME,
                description = DeviceBotText.BOARD_DESCRIPTION,
                alias = DeviceBotKey.tonolink(deviceName),
            )
        } else {
            DeviceBotRequest(
                key = key,
                rawName = deviceName,
                description = DeviceBotText.linkDescription(linkTools),
            )
        }
        return run(request, trackConnection = true)
    }

    /** Automatic trigger for a connected standard GATT peripheral (gated per connection). */
    public suspend fun ensureConnectedGatt(
        peripheralUuid: String,
        name: String,
        profiles: List<String>,
    ): DeviceBotOutcome? {
        val key = DeviceBotKey.gatt(peripheralUuid) ?: return null
        return run(
            DeviceBotRequest(
                key = key,
                rawName = name,
                description = DeviceBotText.gattDescription(profiles),
            ),
            trackConnection = true,
        )
    }

    /** Explicit user toggle of a GATT read/alert grant: bypasses connection gate check, still records handled. */
    public suspend fun gattGrantTurnedOn(
        peripheralUuid: String,
        name: String,
        profiles: List<String>,
    ): DeviceBotOutcome? {
        val key = DeviceBotKey.gatt(peripheralUuid) ?: return null
        return run(
            DeviceBotRequest(
                key = key,
                rawName = name,
                description = DeviceBotText.gattDescription(profiles),
            ),
            trackConnection = false,
        )
    }

    private suspend fun run(request: DeviceBotRequest, trackConnection: Boolean): DeviceBotOutcome? {
        if (trackConnection && !gate.shouldHandle(request.key)) return null
        val outcome = binder.ensure(request)
        if (trackConnection || request.key.startsWith("gatt:")) {
            gate.recordHandled(key = request.key, alias = request.alias, outcome = outcome)
        }
        return outcome
    }
}
