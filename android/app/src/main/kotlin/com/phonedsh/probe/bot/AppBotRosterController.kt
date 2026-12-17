// SPDX-License-Identifier: MIT
package com.phonedsh.probe.bot

import android.content.SharedPreferences
import com.phonedsh.bot.devicebot.AndroidTvGuide
import com.phonedsh.bot.profile.BotFishAppearance
import com.phonedsh.bot.profile.BotProfile
import com.phonedsh.bot.profile.BotRosterDeleteOutcome
import com.phonedsh.bot.profile.BotRosterRules
import com.phonedsh.ui.bot.state.BotDrawerIntent
import com.phonedsh.ui.bot.state.BotNameValidation
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal class AppBotRosterController(
    private val store: AppBotProfileStore,
    private val clock: () -> Long,
    private val preferences: SharedPreferences,
    private val onBotCreated: (String) -> Unit = {},
    private val newDriver: (String) -> AppBotChatDriver,
) : AutoCloseable {
    private var roster = store.read()
    private var selected = AppBotRoster.context(roster, preferences.getString(SELECTED_BOT_KEY, null)).botID
    private val drivers = mutableMapOf<String, AppBotChatDriver>()
    private val current = MutableStateFlow(platform())
    val state = current.asStateFlow()

    fun apply(intent: BotDrawerIntent) {
        val createdBotId: String? = synchronized(this) {
            var created: String? = null
            when (intent) {
                is BotDrawerIntent.Create -> {
                    val name = checkedName(intent.name)
                    val now = clock()
                    val profile = BotProfile(
                        id = UUID.randomUUID().toString(),
                        name = name,
                        fishColor = intent.color,
                        fishHairstyle = intent.hairstyle,
                        nameExplicit = true,
                        createdAt = now,
                        updatedAt = now,
                    )
                    // The first regular Bot becomes main even when the
                    // device-hub preset was auto-picked before it.
                    val firstRegular = roster.bots.all { it.id == BotProfile.DEVICE_HUB_PRESET_ID }
                    val next = roster.copy(
                        bots = roster.bots + profile,
                        mainBotID = if (firstRegular) profile.id else roster.mainBotID,
                    )
                    store.write(next)
                    if (firstRegular) store.setMain(profile.id)
                    roster = next
                    selected = profile.id
                    created = profile.id
                }
                is BotDrawerIntent.Select -> {
                    if (roster.bots.none { it.id == intent.botID }) return
                    selected = intent.botID
                }
                is BotDrawerIntent.Rename -> {
                    val name = checkedName(intent.name)
                    val next = roster.copy(bots = roster.bots.map {
                        if (it.id == intent.botID) it.copy(name = name, nameExplicit = true, updatedAt = clock()) else it
                    })
                    store.write(next)
                    roster = next
                }
                is BotDrawerIntent.SetHidden -> {
                    val next = roster.copy(bots = roster.bots.map {
                        if (it.id == intent.botID) it.copy(hiddenByUser = intent.hidden, updatedAt = clock()) else it
                    })
                    store.write(next)
                    roster = next
                }
                is BotDrawerIntent.SetMain -> {
                    if (roster.bots.none { it.id == intent.botID }) return
                    val next = roster.copy(
                        mainBotID = intent.botID,
                        bots = roster.bots.map { if (it.id == intent.botID) it.copy(pinned = true) else it },
                    )
                    store.write(next)
                    store.setMain(intent.botID)
                    roster = next
                }
                is BotDrawerIntent.Delete -> {
                    val outcome = BotRosterRules.delete(roster.bots.map { it.id }, roster.mainBotID, intent.botID)
                    if (outcome !is BotRosterDeleteOutcome.Deleted) return
                    val next = roster.copy(mainBotID = outcome.mainBotID, bots = roster.bots.filter { it.id != intent.botID })
                    store.write(next)
                    roster = next
                    unbindAndroidTvBotLocked(intent.botID)
                    if (selected == intent.botID) selected = checkNotNull(next.mainBotID)
                    drivers.remove(intent.botID)?.close()
                }
                BotDrawerIntent.Retry -> roster = store.read()
                else -> return
            }
            preferences.edit().putString(SELECTED_BOT_KEY, selected).apply()
            current.value = platform()
            created
        }
        if (createdBotId != null) {
            onBotCreated(createdBotId)
        }
    }

    @Synchronized
    fun updateAppearance(botID: String, intent: com.phonedsh.ui.bot.state.BotAppearanceIntent) {
        val profile = roster.bots.firstOrNull { it.id == botID } ?: return
        val changed = when (intent) {
            is com.phonedsh.ui.bot.state.BotAppearanceIntent.SelectColor -> profile.copy(fishColor = intent.color)
            is com.phonedsh.ui.bot.state.BotAppearanceIntent.SelectHairstyle -> profile.copy(fishHairstyle = intent.hairstyle)
            is com.phonedsh.ui.bot.state.BotAppearanceIntent.Rename -> profile.copy(name = checkedName(intent.name), nameExplicit = true)
        }.copy(updatedAt = clock())
        val next = roster.copy(bots = roster.bots.map { if (it.id == botID) changed else it })
        store.write(next)
        roster = next
        current.value = platform()
    }

    @Synchronized
    fun mainBotId(): String? = roster.mainBotID

    /** `device-bot.md` §6 host seam: the current roster for the DeviceBot registry. */
    @Synchronized
    fun deviceBotRoster(): List<com.phonedsh.bot.devicebot.DeviceBotRosterEntry> =
        roster.bots.map { com.phonedsh.bot.devicebot.DeviceBotRosterEntry(id = it.id, name = it.name) }

    /** `device-bot.md` §6 host seam: audited creation of one dedicated device Bot. */
    @Synchronized
    fun createDeviceBot(name: String, description: String): String {
        val now = clock()
        val profile = BotProfile(
            id = UUID.randomUUID().toString(),
            name = checkedName(name),
            description = description,
            nameExplicit = true,
            createdAt = now,
            updatedAt = now,
        )
        val next = roster.copy(bots = roster.bots + profile)
        store.write(next)
        roster = next
        selected = profile.id
        preferences.edit().putString(SELECTED_BOT_KEY, selected).apply()
        current.value = platform()
        return profile.id
    }

    @Synchronized
    fun driverFor(botId: String): AppBotChatDriver? {
        if (roster.bots.none { it.id == botId }) return null
        return drivers.getOrPut(botId) { newDriver(botId) }
    }

    /**
     * Any Bot in this roster has a live session turn. A driver is only created
     * by [driverFor], so an absent driver never hides a running turn.
     */
    @Synchronized
    internal fun anyTurnBusy(): Boolean = drivers.values.any { it.isTurnBusy() }

    @Synchronized
    fun forgetWorkerAfterErasure() = drivers.values.toList().forEach { it.forgetWorkerAfterErasure() }

    @Synchronized
    fun hasAnyBusyTurn(): Boolean = drivers.values.toList().any { it.hasAnyBusyTurn() }

    @Synchronized
    fun invalidateErasedHistory(botId: String) { drivers[botId]?.invalidateErasedHistory() }

    @Synchronized
    fun domainChanged(botId: String?) {
        drivers[botId]?.domainChanged()
    }

    /**
     * Persists a newer `lastMessageAt` timestamp for [botId] into [AppBotProfileStore]
     * and republishes [state] so the Bot drawer immediately reflects recent activity
     * instead of staying stuck on "还没有消息" (BUG-AND-723).
     */
    @Synchronized
    fun recordMessageActivity(botId: String, timestampMs: Long) {
        if (timestampMs <= 0L) return
        val profile = roster.bots.firstOrNull { it.id == botId } ?: return
        if ((profile.lastMessageAt ?: 0L) >= timestampMs) return
        val next = roster.copy(
            bots = roster.bots.map { candidate ->
                if (candidate.id == botId) {
                    candidate.copy(
                        lastMessageAt = timestampMs,
                        updatedAt = maxOf(candidate.updatedAt, timestampMs),
                    )
                } else {
                    candidate
                }
            },
        )
        store.write(next)
        roster = next
        current.value = platform()
    }

    @Synchronized
    fun isAndroidTvBot(botId: String): Boolean =
        loadAndroidTvBindingsLocked().values.contains(botId) && roster.bots.any { it.id == botId }

    @Synchronized
    fun hasAndroidTvBots(): Boolean {
        val rosterIds = roster.bots.mapTo(HashSet()) { it.id }
        return loadAndroidTvBindingsLocked().values.any { it in rosterIds }
    }

    fun ensureAndroidTvBot(deviceId: String?, label: String?): String {
        var createdBotId: String? = null
        val botId = synchronized(this) {
            val normalized = deviceId?.let(AndroidTvGuide::normalizeDeviceId)
            val key = if (normalized != null) "adb:tv:$normalized" else "adb:tv"
            val bindings = loadAndroidTvBindingsLocked()
            val rosterIds = roster.bots.mapTo(HashSet()) { it.id }
            val existingId = bindings[key]?.takeIf { it in rosterIds }
                ?: if (key != "adb:tv" && bindings.keys.none { it.startsWith("adb:tv:") && it != key }) {
                    bindings["adb:tv"]?.takeIf { it in rosterIds }?.also { migrated ->
                        bindings[key] = migrated
                        saveAndroidTvBindingsLocked(bindings)
                    }
                } else {
                    null
                }
            val resolvedId = if (existingId != null) {
                existingId
            } else {
                val baseName = AndroidTvGuide.botName(label)
                val takenNames = roster.bots.mapTo(HashSet()) { it.name }
                var uniqueName = baseName
                var suffix = 2
                while (uniqueName in takenNames) {
                    uniqueName = "$baseName $suffix"
                    suffix++
                }
                val now = clock()
                val profile = BotProfile(
                    id = UUID.randomUUID().toString(),
                    name = checkedName(uniqueName),
                    description = AndroidTvGuide.ANDROID_TV_DESCRIPTION,
                    nameExplicit = true,
                    createdAt = now,
                    updatedAt = now,
                )
                val next = roster.copy(bots = roster.bots + profile)
                store.write(next)
                roster = next
                bindings[key] = profile.id
                saveAndroidTvBindingsLocked(bindings)
                createdBotId = profile.id
                profile.id
            }
            selected = resolvedId
            preferences.edit().putString(SELECTED_BOT_KEY, selected).apply()
            current.value = platform()
            resolvedId
        }
        if (createdBotId != null) {
            onBotCreated(createdBotId!!)
        }
        return botId
    }

    private fun loadAndroidTvBindingsLocked(): LinkedHashMap<String, String> {
        val raw = preferences.getString(ANDROID_TV_BINDINGS_KEY, null) ?: return LinkedHashMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return LinkedHashMap()
        val out = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val botId = obj.optString(key, "").trim()
            if (key.isNotEmpty() && botId.isNotEmpty()) out[key] = botId
        }
        return out
    }

    private fun saveAndroidTvBindingsLocked(map: Map<String, String>) {
        val obj = JSONObject()
        for ((k, v) in map) obj.put(k, v)
        preferences.edit().putString(ANDROID_TV_BINDINGS_KEY, obj.toString()).apply()
    }

    private fun unbindAndroidTvBotLocked(botId: String) {
        val bindings = loadAndroidTvBindingsLocked()
        if (bindings.entries.removeIf { it.value == botId }) {
            saveAndroidTvBindingsLocked(bindings)
        }
    }

    private fun checkedName(raw: String): String = raw.trim().also {
        require(BotNameValidation.isValid(it)) { "Bot 名称无效" }
    }

    private fun platform(): BotPlatformConfig {
        val context = AppBotRoster.context(roster, selected)
        val profile = roster.bots.first { it.id == context.botID }
        return BotPlatformConfig(
            driver = drivers.getOrPut(profile.id) { newDriver(profile.id) },
            context = context,
            appearance = BotFishAppearance.resolve(profile),
            roster = AppBotRoster.entries(roster),
            isMainBot = profile.id == roster.mainBotID,
            description = profile.description,
        )
    }

    private companion object {
        const val SELECTED_BOT_KEY = "phoneDSH.bot.selectedBotID"
        const val ANDROID_TV_BINDINGS_KEY = "phoneDSH.bot.androidTvBindings.v1"
    }

    @Synchronized
    override fun close() {
        drivers.values.forEach(AppBotChatDriver::close)
        drivers.clear()
    }
}
