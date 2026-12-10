// phone-dsh — :app / com.phonedsh.probe.phonetools: Android native phone.* dispatcher.
// SPDX-License-Identifier: MIT
//
// Implements `:dsh`'s pure-Kotlin [PhoneCapabilityDispatcher] over the dual
// gate ([AndroidPhoneCapabilityGate]) and the five Android capability providers.
// Strictly fail-closed: dual-gate authorization always runs BEFORE argument
// parsing or any framework read/write.

package com.phonedsh.probe.phonetools

import android.content.Context
import com.phonedsh.dsh.host.PhoneCapabilityDispatcher
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolError
import com.phonedsh.dsh.host.PhoneToolException
import com.phonedsh.dsh.host.PhoneToolPayload
import com.phonedsh.probe.PhoneCapabilityToggleStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Production Android implementation of [PhoneCapabilityDispatcher] for CAP-01.
 *
 * Covers the 12 native `phone.*` tools while enforcing the dual gate
 * (`PhoneCapabilityToggleStore` + OS permissions/hardware), `SecurityException`
 * safety net, `CancellationException` propagation, and the 256 KiB UTF-8 envelope cap.
 */
internal class AndroidPhoneTools(
    private val gate: AndroidPhoneCapabilityGate,
    private val deviceStatus: AndroidDeviceStatusProvider,
    private val clipboardAndNotify: AndroidClipboardAndNotifyProvider,
    private val locationAndMotion: AndroidLocationAndMotionProvider,
    private val personalData: AndroidPersonalDataProvider,
    private val localNetwork: AndroidLocalNetworkProvider,
) : PhoneCapabilityDispatcher {

    override val supportedTools: Set<String> = AndroidPhoneToolRoutes.SUPPORTED_TOOLS

    override suspend fun dispatch(tool: String, argumentsJson: String): String {
        val normalizedTool = tool.removePrefix(PHONE_PREFIX)
        val route = AndroidPhoneToolRoutes.routes[normalizedTool]
        return try {
            // Fail-closed: run dual gate BEFORE parsing or validating arguments.
            val decision = gate.authorize(normalizedTool)
            val args = PhoneToolEnvelope.parseArguments(argumentsJson)
            val payload: PhoneToolPayload = when (normalizedTool) {
                AndroidPhoneToolRoutes.TOOL_INFO -> deviceStatus.info()
                AndroidPhoneToolRoutes.TOOL_DEVICE_STATUS -> deviceStatus.deviceStatus()
                AndroidPhoneToolRoutes.TOOL_CLIPBOARD_READ -> clipboardAndNotify.clipboardRead()
                AndroidPhoneToolRoutes.TOOL_CLIPBOARD_WRITE -> clipboardAndNotify.clipboardWrite(args)
                AndroidPhoneToolRoutes.TOOL_NOTIFY_LOCAL -> clipboardAndNotify.notifyLocal(args)
                AndroidPhoneToolRoutes.TOOL_LOCATION_CURRENT ->
                    locationAndMotion.locationCurrent(args, decision.scope)
                AndroidPhoneToolRoutes.TOOL_CONTACTS_GET -> personalData.contactsGet(args)
                AndroidPhoneToolRoutes.TOOL_CALENDAR_LIST -> personalData.calendarList(args)
                AndroidPhoneToolRoutes.TOOL_PHOTOS_RECENT -> personalData.photosRecent(args, decision.scope)
                AndroidPhoneToolRoutes.TOOL_PHOTOS_SEARCH -> personalData.photosSearch(args, decision.scope)
                AndroidPhoneToolRoutes.TOOL_MOTION_STEPS -> locationAndMotion.motionSteps(args)
                AndroidPhoneToolRoutes.TOOL_NETWORK_BROWSE -> localNetwork.networkBrowse(args)
                else -> throw PhoneToolException(PhoneToolError.UnknownTool(normalizedTool))
            }
            PhoneToolEnvelope.success(
                tool = normalizedTool,
                payload = payload.copy(scope = decision.scope),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (toolError: PhoneToolException) {
            PhoneToolEnvelope.failure(normalizedTool, toolError.error)
        } catch (_: SecurityException) {
            val capability = route?.capability
            if (capability != null) {
                PhoneToolEnvelope.failure(
                    normalizedTool,
                    PhoneToolError.PermissionDenied(
                        capabilityId = capability.id,
                        capabilityTitle = capability.title,
                    ),
                )
            } else {
                PhoneToolEnvelope.failure(
                    normalizedTool,
                    PhoneToolError.Unavailable(null, "permission_denied"),
                )
            }
        } catch (failure: Exception) {
            PhoneToolEnvelope.failure(
                normalizedTool,
                PhoneToolError.Unavailable(
                    capabilityId = route?.capability?.id,
                    detail = failure.javaClass.simpleName,
                ),
            )
        }
    }

    companion object {
        private const val PHONE_PREFIX: String = "phone."

        /**
         * Builds the live [AndroidPhoneTools] dispatcher.
         *
         * [toggleStoreProvider] is evaluated lazily on every `dispatch()` call so
         * wiring from `ProbeEngineViewModel` never touches an uninitialized
         * `by lazy` property during ViewModel construction.
         */
        fun create(
            context: Context,
            clipboardDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            nowMillis: () -> Long = System::currentTimeMillis,
            toggleStoreProvider: () -> PhoneCapabilityToggleStore,
        ): AndroidPhoneTools {
            val appContext = context.applicationContext ?: context
            return AndroidPhoneTools(
                gate = AndroidPhoneCapabilityGate(
                    AndroidPhoneCapabilityGate.liveSnapshotProvider(appContext, toggleStoreProvider),
                ),
                deviceStatus = AndroidDeviceStatusProvider.create(appContext, nowMillis),
                clipboardAndNotify = AndroidClipboardAndNotifyProvider.create(appContext, clipboardDispatcher),
                locationAndMotion = AndroidLocationAndMotionProvider.create(appContext),
                personalData = AndroidPersonalDataProvider.create(appContext, nowMillis),
                localNetwork = AndroidLocalNetworkProvider.create(appContext, ioDispatcher),
            )
        }
    }
}
