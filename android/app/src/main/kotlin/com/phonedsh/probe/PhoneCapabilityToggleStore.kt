// Persistent Android app-level capability toggles and platform visibility rules (BUG-AND-714).
// SPDX-License-Identifier: MIT
//
// iOS-exclusive frameworks (HomeKit, ActivityKit Live Activity, Apple Reminders,
// Siri Shortcuts) do not exist on Android and previously rendered permanently
// disabled "当前设备不可用" rows. Production Android hides those four iOS-only rows
// while persisting real user toggles for authorized Android capabilities.
package com.phonedsh.probe

import android.content.Context
import com.phonedsh.ui.page.PhoneCapability
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch

/**
 * Capabilities that rely on iOS-only system frameworks with no Android counterpart.
 *
 * Kept out of the production Android PhonePermissions list and summary count,
 * while preserving the full 22-entry [PhoneCapability] enum for `:lib` parity tests.
 */
internal val ANDROID_HIDDEN_CAPABILITIES: Set<PhoneCapability> = setOf(
    PhoneCapability.HOMEKIT,
    PhoneCapability.LIVE_ACTIVITY,
    PhoneCapability.REMINDERS,
    PhoneCapability.SHORTCUTS,
)

/** Persistence backend for [PhoneCapabilityToggleStore]; injectable for JVM unit tests. */
internal interface PhoneCapabilityTogglePersistence {
    fun load(): Set<String>
    fun save(ids: Set<String>)
}

/**
 * Durable store of the user's app-level enable switches on Android.
 *
 * Turning a switch on/off updates [enabled] reactively and persists across app restarts.
 * [PhoneCapability.DEVICE] is always on (`readOnlyAlwaysOn`) and is never stored here.
 */
internal class PhoneCapabilityToggleStore(
    private val persistence: PhoneCapabilityTogglePersistence,
    asyncInit: Boolean = false,
) {
    private val _enabled = MutableStateFlow(
        if (asyncInit) emptySet() else decodeCapabilities(persistence.load()),
    )
    val enabled: StateFlow<Set<PhoneCapability>> = _enabled.asStateFlow()

    @Volatile
    private var userMutated = false

    init {
        if (asyncInit) {
            kotlinx.coroutines.CoroutineScope(
                kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
            ).launch {
                val loaded = decodeCapabilities(persistence.load())
                if (!userMutated) {
                    _enabled.value = loaded
                }
            }
        }
    }

    fun setEnabled(capability: PhoneCapability, enabled: Boolean): Set<PhoneCapability> {
        if (capability.readOnlyAlwaysOn || capability in ANDROID_HIDDEN_CAPABILITIES) {
            return _enabled.value
        }
        userMutated = true
        val next = _enabled.updateAndGet { current ->
            if (enabled) current + capability else current - capability
        }
        persistence.save(next.map(PhoneCapability::id).toSet())
        return next
    }

    private fun decodeCapabilities(rawIds: Set<String>): Set<PhoneCapability> {
        val byId = PhoneCapability.entries.associateBy(PhoneCapability::id)
        return rawIds.mapNotNull(byId::get)
            .filterNot { it.readOnlyAlwaysOn || it in ANDROID_HIDDEN_CAPABILITIES }
            .toSet()
    }

    companion object {
        private const val PREFS_NAME = "pdsh.phone_capability_toggles"
        private const val KEY_ENABLED_IDS = "enabled_ids"

        fun create(context: Context): PhoneCapabilityToggleStore {
            val appContext = context.applicationContext
            val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }
            return PhoneCapabilityToggleStore(
                persistence = object : PhoneCapabilityTogglePersistence {
                    override fun load(): Set<String> =
                        prefs.getStringSet(KEY_ENABLED_IDS, emptySet())?.toSet().orEmpty()

                    override fun save(ids: Set<String>) {
                        prefs.edit().putStringSet(KEY_ENABLED_IDS, ids.toSet()).apply()
                    }
                },
                asyncInit = true,
            )
        }
    }
}
