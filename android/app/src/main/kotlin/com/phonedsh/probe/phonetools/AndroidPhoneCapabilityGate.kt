// phone-dsh — :app / com.phonedsh.probe.phonetools: dual-gate authorization for phone.* tools.
// SPDX-License-Identifier: MIT
//
// Enforces the fail-closed dual gate before any argument parsing or Android
// framework call runs:
//   1. In-app capability switch (`PhoneCapabilityToggleStore`, with `DEVICE`
//      always enabled as `readOnlyAlwaysOn`).
//   2. Android hardware presence and OS runtime permission state (including
//      Android 14+ partial photo access `READ_MEDIA_VISUAL_USER_SELECTED`).

package com.phonedsh.probe.phonetools

import android.content.Context
import com.phonedsh.domain.device.AndroidDeviceCapabilities
import com.phonedsh.domain.device.AndroidHostPermissions
import com.phonedsh.domain.device.HostPermissionReadings
import com.phonedsh.dsh.host.PhoneToolError
import com.phonedsh.dsh.host.PhoneToolException
import com.phonedsh.probe.PhoneCapabilityToggleStore
import com.phonedsh.probe.PhonePermissionAsks
import com.phonedsh.ui.page.PhoneCapability

/** Static route metadata for one supported native `phone.*` subcommand. */
internal data class PhoneToolRoute(
    val capability: PhoneCapability,
    val scopeName: String,
    val writes: Boolean = false,
)

/** Snapshot of app-level switches and OS permission readings evaluated by the gate. */
internal data class PhonePermissionSnapshot(
    val readings: HostPermissionReadings,
    val askedPermissions: Set<String>,
    val enabledCapabilities: Set<PhoneCapability>,
)

/** Injectable seam supplying a point-in-time [PhonePermissionSnapshot]. */
internal fun interface PhonePermissionSnapshotProvider {
    fun read(): PhonePermissionSnapshot
}

/** Result of a successful authorization check. */
internal data class GateDecision(
    val scope: String,
    val route: PhoneToolRoute,
    val snapshot: PhonePermissionSnapshot,
)

/** Catalog of the 12 native Android `phone.*` tools implemented by CAP-01. */
internal object AndroidPhoneToolRoutes {
    const val TOOL_INFO: String = "info"
    const val TOOL_DEVICE_STATUS: String = "device.status"
    const val TOOL_CLIPBOARD_READ: String = "clipboard.read"
    const val TOOL_CLIPBOARD_WRITE: String = "clipboard.write"
    const val TOOL_NOTIFY_LOCAL: String = "notify.local"
    const val TOOL_LOCATION_CURRENT: String = "location.current"
    const val TOOL_CONTACTS_GET: String = "contacts.get"
    const val TOOL_CALENDAR_LIST: String = "calendar.list"
    const val TOOL_PHOTOS_RECENT: String = "photos.recent"
    const val TOOL_PHOTOS_SEARCH: String = "photos.search"
    const val TOOL_MOTION_STEPS: String = "motion.steps"
    const val TOOL_NETWORK_BROWSE: String = "network.browse"

    /** Android 14+ (API 34) partial photo access permission string. */
    const val READ_MEDIA_VISUAL_USER_SELECTED: String =
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED"

    val routes: Map<String, PhoneToolRoute> = linkedMapOf(
        TOOL_INFO to PhoneToolRoute(PhoneCapability.DEVICE, "device.read"),
        TOOL_DEVICE_STATUS to PhoneToolRoute(PhoneCapability.DEVICE, "device.read"),
        TOOL_CLIPBOARD_READ to PhoneToolRoute(PhoneCapability.CLIPBOARD, "clipboard.read"),
        TOOL_CLIPBOARD_WRITE to PhoneToolRoute(PhoneCapability.CLIPBOARD, "clipboard.write", writes = true),
        TOOL_NOTIFY_LOCAL to PhoneToolRoute(PhoneCapability.NOTIFICATIONS, "notifications" + ".local", writes = true),
        TOOL_LOCATION_CURRENT to PhoneToolRoute(PhoneCapability.LOCATION, "location.current"),
        TOOL_CONTACTS_GET to PhoneToolRoute(PhoneCapability.CONTACTS, "contacts.read"),
        TOOL_CALENDAR_LIST to PhoneToolRoute(PhoneCapability.CALENDAR, "calendar.read"),
        TOOL_PHOTOS_RECENT to PhoneToolRoute(PhoneCapability.PHOTOS, "photos.metadata.read"),
        TOOL_PHOTOS_SEARCH to PhoneToolRoute(PhoneCapability.PHOTOS, "photos.metadata.read"),
        TOOL_MOTION_STEPS to PhoneToolRoute(PhoneCapability.MOTION, "motion.steps.read"),
        TOOL_NETWORK_BROWSE to PhoneToolRoute(PhoneCapability.LOCAL_NETWORK, "network.local.browse"),
    )

    val SUPPORTED_TOOLS: Set<String> = routes.keys
}

/**
 * Dual-gate authorization controller for Android native `phone.*` tools.
 *
 * Fail-closed: every undeclared permission yields `permission_denied` (never
 * `permission_required`), and every disabled toggle yields `capability_disabled`
 * before OS permission checks or argument parsing ever run.
 */
internal class AndroidPhoneCapabilityGate(
    private val snapshotProvider: PhonePermissionSnapshotProvider,
) {
    /**
     * Authorizes [tool] against the current toggle and OS permission snapshot.
     *
     * @throws PhoneToolException when the tool is unknown, disabled, missing
     *   permission, or unavailable on the device.
     */
    fun authorize(tool: String): GateDecision {
        val route = AndroidPhoneToolRoutes.routes[tool]
            ?: throw PhoneToolException(PhoneToolError.UnknownTool(tool))
        val snapshot = snapshotProvider.read()
        val capability = route.capability

        // Gate 1: App-level toggle (`DEVICE` is readOnlyAlwaysOn).
        if (!capability.readOnlyAlwaysOn && capability !in snapshot.enabledCapabilities) {
            throw PhoneToolException(
                PhoneToolError.CapabilityDisabled(
                    capabilityId = capability.id,
                    capabilityTitle = capability.title,
                ),
            )
        }

        // Gate 2: OS hardware availability and runtime permissions.
        val scope = evaluateOsGate(capability, snapshot.readings, snapshot.askedPermissions)
        return GateDecision(scope = scope, route = route, snapshot = snapshot)
    }

    private fun evaluateOsGate(
        capability: PhoneCapability,
        readings: HostPermissionReadings,
        asked: Set<String>,
    ): String = when (capability) {
        PhoneCapability.DEVICE,
        PhoneCapability.CLIPBOARD,
        PhoneCapability.LOCAL_NETWORK,
        -> SCOPE_GRANTED

        PhoneCapability.NOTIFICATIONS -> evaluateNotifications(capability, readings, asked)

        PhoneCapability.LOCATION -> evaluateLocation(capability, readings, asked)

        PhoneCapability.CONTACTS -> evaluateRuntimePermissions(
            capability = capability,
            readings = readings,
            asked = asked,
            permissions = listOf(AndroidHostPermissions.READ_CONTACTS),
        )

        PhoneCapability.CALENDAR -> evaluateRuntimePermissions(
            capability = capability,
            readings = readings,
            asked = asked,
            permissions = listOf(AndroidHostPermissions.READ_CALENDAR),
        )

        PhoneCapability.PHOTOS -> evaluatePhotos(capability, readings, asked)

        PhoneCapability.MOTION -> evaluateMotion(capability, readings, asked)

        else -> throw PhoneToolException(
            PhoneToolError.Unavailable(capability.id, "当前平台不支持${capability.title}"),
        )
    }

    private fun evaluateNotifications(
        capability: PhoneCapability,
        readings: HostPermissionReadings,
        asked: Set<String>,
    ): String {
        if (readings.sdkInt >= 33) {
            val perm = AndroidHostPermissions.POST_NOTIFICATIONS
            if (readings.policyDenied(perm)) {
                throw denied(capability)
            }
            if (!readings.declares(perm)) {
                throw denied(capability)
            }
            if (!readings.granted(perm)) {
                if (perm in asked) throw denied(capability) else throw required(capability)
            }
        }
        return when (readings.notificationsEnabled) {
            true -> SCOPE_GRANTED
            false -> throw denied(capability)
            null -> throw PhoneToolException(
                PhoneToolError.Unavailable(capability.id, "无法读取系统通知开关状态"),
            )
        }
    }

    private fun evaluateLocation(
        capability: PhoneCapability,
        readings: HostPermissionReadings,
        asked: Set<String>,
    ): String {
        if (!readings.locationPresent) {
            throw PhoneToolException(
                PhoneToolError.Unavailable(capability.id, "当前设备不支持定位"),
            )
        }
        if (readings.granted(AndroidHostPermissions.ACCESS_FINE_LOCATION)) {
            return SCOPE_GRANTED
        }
        if (readings.granted(AndroidHostPermissions.ACCESS_COARSE_LOCATION)) {
            return SCOPE_LIMITED
        }
        throw evaluateDeniedOrRequired(
            capability = capability,
            readings = readings,
            asked = asked,
            permissions = listOf(
                AndroidHostPermissions.ACCESS_FINE_LOCATION,
                AndroidHostPermissions.ACCESS_COARSE_LOCATION,
            ),
        )
    }

    private fun evaluatePhotos(
        capability: PhoneCapability,
        readings: HostPermissionReadings,
        asked: Set<String>,
    ): String = when {
        readings.sdkInt >= 34 -> {
            when {
                readings.granted(AndroidHostPermissions.READ_MEDIA_IMAGES) -> SCOPE_GRANTED
                readings.granted(AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED) -> SCOPE_LIMITED
                else -> throw evaluateDeniedOrRequired(
                    capability = capability,
                    readings = readings,
                    asked = asked,
                    permissions = listOf(
                        AndroidHostPermissions.READ_MEDIA_IMAGES,
                        AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED,
                    ),
                )
            }
        }

        readings.sdkInt == 33 -> evaluateRuntimePermissions(
            capability = capability,
            readings = readings,
            asked = asked,
            permissions = listOf(AndroidHostPermissions.READ_MEDIA_IMAGES),
        )

        else -> evaluateRuntimePermissions(
            capability = capability,
            readings = readings,
            asked = asked,
            permissions = listOf(AndroidHostPermissions.READ_EXTERNAL_STORAGE),
        )
    }

    private fun evaluateMotion(
        capability: PhoneCapability,
        readings: HostPermissionReadings,
        asked: Set<String>,
    ): String {
        if (readings.stepCounterPresent == false) {
            throw PhoneToolException(
                PhoneToolError.Unavailable(capability.id, "当前设备不支持计步传感器"),
            )
        }
        if (readings.sdkInt < 29) {
            return SCOPE_GRANTED
        }
        return evaluateRuntimePermissions(
            capability = capability,
            readings = readings,
            asked = asked,
            permissions = listOf(AndroidHostPermissions.ACTIVITY_RECOGNITION),
        )
    }

    private fun evaluateRuntimePermissions(
        capability: PhoneCapability,
        readings: HostPermissionReadings,
        asked: Set<String>,
        permissions: List<String>,
    ): String {
        if (permissions.any(readings::granted)) {
            return SCOPE_GRANTED
        }
        throw evaluateDeniedOrRequired(capability, readings, asked, permissions)
    }

    private fun evaluateDeniedOrRequired(
        capability: PhoneCapability,
        readings: HostPermissionReadings,
        asked: Set<String>,
        permissions: List<String>,
    ): PhoneToolException {
        val declared = permissions.filter(readings::declares)
        // Undeclared permission must never return `permission_required`:
        // the app cannot raise a runtime dialog for an undeclared permission.
        if (declared.isEmpty()) return denied(capability)
        if (declared.any(readings::policyDenied)) return denied(capability)
        if (declared.any(asked::contains)) return denied(capability)
        return required(capability)
    }

    private fun denied(capability: PhoneCapability): PhoneToolException = PhoneToolException(
        PhoneToolError.PermissionDenied(
            capabilityId = capability.id,
            capabilityTitle = capability.title,
        ),
    )

    private fun required(capability: PhoneCapability): PhoneToolException = PhoneToolException(
        PhoneToolError.PermissionRequired(
            capabilityId = capability.id,
            capabilityTitle = capability.title,
        ),
    )

    companion object {
        const val SCOPE_GRANTED: String = "granted"
        const val SCOPE_LIMITED: String = "limited"

        /**
         * Builds the live Android snapshot provider using a lazy [toggleStoreProvider]
         * so wiring during ViewModel construction never touches an uninitialized
         * `by lazy` store.
         */
        fun liveSnapshotProvider(
            context: Context,
            toggleStoreProvider: () -> PhoneCapabilityToggleStore,
        ): PhonePermissionSnapshotProvider {
            val appContext = context.applicationContext ?: context
            return PhonePermissionSnapshotProvider {
                val platform = AndroidDeviceCapabilities.platformFacts(appContext)
                val readings = AndroidHostPermissions(appContext, platform).read()
                PhonePermissionSnapshot(
                    readings = readings,
                    askedPermissions = PhonePermissionAsks.asked(),
                    enabledCapabilities = toggleStoreProvider().enabled.value,
                )
            }
        }
    }
}
