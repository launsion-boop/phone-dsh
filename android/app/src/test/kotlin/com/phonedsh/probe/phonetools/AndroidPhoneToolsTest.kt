// phone-dsh — :app unit tests: AndroidPhoneTools full 12-tool matrix, dual gate, and edge cases.
// SPDX-License-Identifier: MIT

package com.phonedsh.probe.phonetools

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.location.LocationManager
import android.net.Uri
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import com.phonedsh.domain.device.AndroidHostPermissions
import com.phonedsh.domain.device.HostPermissionReadings
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.probe.PhoneCapabilityTogglePersistence
import com.phonedsh.probe.PhoneCapabilityToggleStore
import com.phonedsh.ui.page.PhoneCapability
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidPhoneToolsTest {

    private val fixedNowMs: Long = 1_764_000_000_000L // 2025-11-24T16:00:00Z

    private class CloseTrackingMatrixCursor(
        columns: Array<String>,
        private val throwOnMove: Boolean = false,
    ) : MatrixCursor(columns) {
        var closeCount: Int = 0
            private set

        override fun getCount(): Int {
            if (throwOnMove) throw IllegalStateException("cursor boom")
            return super.getCount()
        }

        override fun close() {
            closeCount++
            super.close()
        }
    }

    private class RecordingContentProvider(
        private val queryHandler: (
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ) -> Cursor?,
    ) : ContentProvider() {
        data class QueryCall(
            val uri: Uri,
            val selection: String?,
            val selectionArgs: List<String>?,
        )

        val queries = ArrayList<QueryCall>()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            queries.add(QueryCall(uri, selection, selectionArgs?.toList()))
            return queryHandler(uri, projection, selection, selectionArgs, sortOrder)
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private class InMemoryTogglePersistence(initial: Set<String> = emptySet()) : PhoneCapabilityTogglePersistence {
        var stored: Set<String> = initial
        override fun load(): Set<String> = stored
        override fun save(ids: Set<String>) {
            stored = ids
        }
    }

    private fun readings(
        sdkInt: Int = 34,
        declared: Set<String> = emptySet(),
        granted: Set<String> = emptySet(),
        policyDenied: Set<String> = emptySet(),
        notificationsEnabled: Boolean? = true,
        locationPresent: Boolean = true,
        stepCounterPresent: Boolean? = true,
    ): HostPermissionReadings = HostPermissionReadings(
        sdkInt = sdkInt,
        declaredPermissions = declared + granted + policyDenied,
        grantedPermissions = granted,
        policyDeniedPermissions = policyDenied,
        notificationsEnabled = notificationsEnabled,
        notificationPolicyAccessGranted = false,
        cameraPresent = true,
        microphonePresent = true,
        locationPresent = locationPresent,
        bluetoothPresent = true,
        biometricHardwarePresent = true,
        deviceSecure = true,
        stepCounterPresent = stepCounterPresent,
        speechRecognitionAvailable = true,
    )

    private fun allGrantedReadings(sdkInt: Int = 34): HostPermissionReadings {
        val perms = buildSet {
            add(AndroidHostPermissions.READ_CONTACTS)
            add(AndroidHostPermissions.READ_CALENDAR)
            add(AndroidHostPermissions.ACCESS_FINE_LOCATION)
            add(AndroidHostPermissions.ACCESS_COARSE_LOCATION)
            add(AndroidHostPermissions.POST_NOTIFICATIONS)
            add(AndroidHostPermissions.ACTIVITY_RECOGNITION)
            if (sdkInt >= 33) {
                add(AndroidHostPermissions.READ_MEDIA_IMAGES)
            } else {
                add(AndroidHostPermissions.READ_EXTERNAL_STORAGE)
            }
            if (sdkInt >= 34) {
                add(AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED)
            }
        }
        return readings(sdkInt = sdkInt, declared = perms, granted = perms)
    }

    private fun sampleDeviceReading(): DeviceStatusReading = DeviceStatusReading(
        model = "Pixel 9 Pro",
        manufacturer = "Google",
        brand = "google",
        device = "caiman",
        sdkInt = 35,
        release = "15",
        abis = listOf("arm64-v8a"),
        densityDpi = 480,
        density = 3.0,
        widthPx = 1280,
        heightPx = 2856,
        batteryLevelPercent = 76,
        batteryState = "charging",
        freeDiskBytes = 64_000_000_000L,
        totalDiskBytes = 256_000_000_000L,
        darkMode = true,
        thermalState = "nominal",
        lowPowerMode = false,
        totalMemoryBytes = 12L * 1024L * 1024L * 1024L,
        availableMemoryBytes = 6L * 1024L * 1024L * 1024L,
        lowMemory = false,
        networkConnected = true,
        networkTransport = "wifi",
        processorCount = 8,
        timeZoneId = "Asia/Shanghai",
    )

    private fun buildTools(
        context: Context = ApplicationProvider.getApplicationContext(),
        snapshotProvider: PhonePermissionSnapshotProvider,
        deviceStatus: AndroidDeviceStatusProvider = AndroidDeviceStatusProvider(
            reader = DeviceStatusReader { sampleDeviceReading() },
            nowMillis = { fixedNowMs },
        ),
        clipboardAndNotify: AndroidClipboardAndNotifyProvider = AndroidClipboardAndNotifyProvider.create(
            context = context,
            clipboardDispatcher = Dispatchers.Unconfined,
        ),
        locationAndMotion: AndroidLocationAndMotionProvider = AndroidLocationAndMotionProvider(
            locationFetcher = LocationFixFetcher { scope, _, _ ->
                LocationSnapshot(
                    latitude = 31.2304,
                    longitude = 121.4737,
                    accuracyMeters = if (scope == "limited") 500f else 8f,
                    altitudeMeters = 12.0,
                    provider = if (scope == "limited") LocationManager.NETWORK_PROVIDER else LocationManager.GPS_PROVIDER,
                    timestampMillis = fixedNowMs,
                )
            },
            stepCounterReader = StepCounterReader {
                StepCounterSnapshot(
                    stepsSinceBoot = 4321L,
                    sensorName = "Fake Step Counter",
                    timestampMillis = fixedNowMs,
                )
            },
        ),
        personalData: AndroidPersonalDataProvider = AndroidPersonalDataProvider(
            contentResolver = context.contentResolver,
            nowMillis = { fixedNowMs },
        ),
        localNetwork: AndroidLocalNetworkProvider = AndroidLocalNetworkProvider(
            runner = LocalNetworkBrowseRunner {
                LocalNetworkBrowseResult(
                    status = AndroidLocalNetworkProvider.STATUS_OK,
                    detail = "发现 1 个局域网服务",
                    items = listOf(
                        LocalNetworkServiceItem(
                            id = "mcp-1",
                            name = "Studio Mac",
                            url = "https://studio.example.invalid:8443/mcp",
                        ),
                    ),
                )
            },
        ),
    ): AndroidPhoneTools = AndroidPhoneTools(
        gate = AndroidPhoneCapabilityGate(snapshotProvider),
        deviceStatus = deviceStatus,
        clipboardAndNotify = clipboardAndNotify,
        locationAndMotion = locationAndMotion,
        personalData = personalData,
        localNetwork = localNetwork,
    )

    private fun dispatchJson(tools: AndroidPhoneTools, tool: String, args: String = "{}"): JSONObject =
        JSONObject(runBlocking { tools.dispatch(tool, args) })

    // -----------------------------------------------------------------------
    // 1. Device tools (`info`, `device.status`) & real ToggleStore integration
    // -----------------------------------------------------------------------

    @Test
    fun deviceInfoAndStatusAlwaysSucceedEvenWithAllTogglesOff() {
        val toggleStore = PhoneCapabilityToggleStore(InMemoryTogglePersistence(emptySet()))
        val tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = toggleStore.enabled.value,
                )
            },
        )

        val info = dispatchJson(tools, "info")
        assertTrue(info.getBoolean("ok"))
        assertEquals("info", info.getString("tool"))
        assertEquals("granted", info.getString("scope"))
        assertEquals("model", info.getString("egress"))
        assertEquals("Pixel 9 Pro", info.getJSONObject("data").getString("model"))
        assertEquals(35, info.getJSONObject("data").getInt("sdk"))

        val status = dispatchJson(tools, "phone.device.status")
        assertTrue(status.getBoolean("ok"))
        assertEquals("device.status", status.getString("tool"))
        val data = status.getJSONObject("data")
        assertEquals(76, data.getJSONObject("battery").getInt("levelPercent"))
        assertEquals("charging", data.getJSONObject("battery").getString("state"))
        assertEquals(64_000_000_000L, data.getLong("freeDisk"))
        assertTrue(data.getBoolean("darkMode"))
        assertEquals("nominal", data.getString("thermal"))
        assertEquals("high", data.getString("memoryTier"))
        assertEquals("wifi", data.getJSONObject("network").getString("transport"))
        assertEquals(PhoneToolEnvelope.iso8601(fixedNowMs), data.getString("at"))

        // Verify toggleable capability is blocked until switched on in PhoneCapabilityToggleStore
        val blockedClip = dispatchJson(tools, "clipboard.read")
        assertFalse(blockedClip.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_CAPABILITY_DISABLED, blockedClip.getJSONObject("error").getString("code"))
        assertEquals("clipboard", blockedClip.getJSONObject("error").getString("capability"))

        toggleStore.setEnabled(PhoneCapability.CLIPBOARD, true)
        val allowedClip = dispatchJson(tools, "clipboard.write", """{"confirmed":true,"text":"hello"}""")
        assertTrue(allowedClip.getBoolean("ok"))
    }

    // -----------------------------------------------------------------------
    // 2. Dual-gate fail-closed ordering & OS permission matrix
    // -----------------------------------------------------------------------

    @Test
    fun gateRunsBeforeArgumentParsingWhenToggleIsOffOrPermissionDenied() {
        val toolsOff = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = emptySet(),
                )
            },
        )
        // Malformed JSON must still yield capability_disabled, NOT invalid_arguments
        val disabled = dispatchJson(toolsOff, "clipboard.write", "{malformed-json")
        assertFalse(disabled.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_CAPABILITY_DISABLED, disabled.getJSONObject("error").getString("code"))

        // Toggle ON but permission undeclared => permission_denied BEFORE argument parsing
        val toolsDenied = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(sdkInt = 34),
                    askedPermissions = emptySet(),
                    enabledCapabilities = PhoneCapability.entries.toSet(),
                )
            },
        )
        val denied = dispatchJson(toolsDenied, "contacts.get", "{malformed-json")
        assertFalse(denied.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_PERMISSION_DENIED, denied.getJSONObject("error").getString("code"))
        assertEquals(PhoneToolEnvelope.SETTINGS_URL, denied.getJSONObject("error").getString("settings_url"))
    }

    @Test
    fun runtimePermissionStatesDistinguishUndeclaredRequiredDeniedAndPolicyDenied() {
        // 1. Undeclared => permission_denied (never permission_required)
        val undeclaredTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(sdkInt = 34, declared = emptySet(), granted = emptySet()),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CONTACTS, PhoneCapability.CALENDAR),
                )
            },
        )
        val undeclared = dispatchJson(undeclaredTools, "contacts.get")
        assertEquals(PhoneToolEnvelope.CODE_PERMISSION_DENIED, undeclared.getJSONObject("error").getString("code"))

        // 2. Declared + never asked => permission_required
        val requiredTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        declared = setOf(AndroidHostPermissions.READ_CONTACTS),
                        granted = emptySet(),
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CONTACTS),
                )
            },
        )
        val required = dispatchJson(requiredTools, "contacts.get")
        assertEquals(PhoneToolEnvelope.CODE_PERMISSION_REQUIRED, required.getJSONObject("error").getString("code"))
        assertTrue(required.getJSONObject("error").isNull("settings_url"))

        // 3. Declared + already asked (refused) => permission_denied
        val refusedTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        declared = setOf(AndroidHostPermissions.READ_CONTACTS),
                        granted = emptySet(),
                    ),
                    askedPermissions = setOf(AndroidHostPermissions.READ_CONTACTS),
                    enabledCapabilities = setOf(PhoneCapability.CONTACTS),
                )
            },
        )
        val refused = dispatchJson(refusedTools, "contacts.get")
        assertEquals(PhoneToolEnvelope.CODE_PERMISSION_DENIED, refused.getJSONObject("error").getString("code"))
        assertEquals(PhoneToolEnvelope.SETTINGS_URL, refused.getJSONObject("error").getString("settings_url"))

        // 4. Policy denied by device admin => permission_denied
        val policyTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        declared = setOf(AndroidHostPermissions.READ_CALENDAR),
                        policyDenied = setOf(AndroidHostPermissions.READ_CALENDAR),
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CALENDAR),
                )
            },
        )
        val policyDenied = dispatchJson(policyTools, "calendar.list")
        assertEquals(PhoneToolEnvelope.CODE_PERMISSION_DENIED, policyDenied.getJSONObject("error").getString("code"))
    }

    @Test
    fun notificationsGateChecksPostNotificationsOnApi33PlusAndAppOpAcrossAllLevels() {
        // API 33+, POST_NOTIFICATIONS declared & not asked => permission_required
        val toolsReq = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        declared = setOf(AndroidHostPermissions.POST_NOTIFICATIONS),
                        granted = emptySet(),
                        notificationsEnabled = true,
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.NOTIFICATIONS),
                )
            },
        )
        assertEquals(
            PhoneToolEnvelope.CODE_PERMISSION_REQUIRED,
            dispatchJson(toolsReq, "notify.local", """{"confirmed":true,"title":"Hi","body":"Body"}""")
                .getJSONObject("error").getString("code"),
        )

        // API 33+, POST_NOTIFICATIONS granted, but app-op notificationsEnabled=false => permission_denied
        val toolsAppOpOff = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        declared = setOf(AndroidHostPermissions.POST_NOTIFICATIONS),
                        granted = setOf(AndroidHostPermissions.POST_NOTIFICATIONS),
                        notificationsEnabled = false,
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.NOTIFICATIONS),
                )
            },
        )
        assertEquals(
            PhoneToolEnvelope.CODE_PERMISSION_DENIED,
            dispatchJson(toolsAppOpOff, "notify.local", """{"confirmed":true,"title":"Hi","body":"Body"}""")
                .getJSONObject("error").getString("code"),
        )

        // API 32, notificationsEnabled=null => unavailable
        val toolsNullOp = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(sdkInt = 32, notificationsEnabled = null),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.NOTIFICATIONS),
                )
            },
        )
        assertEquals(
            PhoneToolEnvelope.CODE_UNAVAILABLE,
            dispatchJson(toolsNullOp, "notify.local", """{"confirmed":true,"title":"Hi","body":"Body"}""")
                .getJSONObject("error").getString("code"),
        )
    }

    // -----------------------------------------------------------------------
    // 3. Clipboard & Local Notification (real Robolectric Android services)
    // -----------------------------------------------------------------------

    @Test
    fun clipboardReadWriteAndUtf8TruncationWorkThroughRealClipboardManager() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.clearPrimaryClip()

        val tools = buildTools(
            context = context,
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CLIPBOARD),
                )
            },
        )

        // Empty clipboard => no_data
        val empty = dispatchJson(tools, "clipboard.read")
        assertFalse(empty.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_NO_DATA, empty.getJSONObject("error").getString("code"))

        // Write without confirmed=true => invalid_arguments
        val unconfirmed = dispatchJson(tools, "clipboard.write", """{"text":"hi"}""")
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, unconfirmed.getJSONObject("error").getString("code"))

        // Write > 8 KiB UTF-8 => invalid_arguments
        val tooLongUtf8 = "汉".repeat(3000) // 9000 UTF-8 bytes
        val writeTooLarge = dispatchJson(tools, "clipboard.write", JSONObject().put("confirmed", true).put("text", tooLongUtf8).toString())
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, writeTooLarge.getJSONObject("error").getString("code"))

        // Valid write & read back
        val written = dispatchJson(tools, "clipboard.write", """{"confirmed":true,"text":"你好 PhoneDSH 🚀"}""")
        assertTrue(written.getBoolean("ok"))
        assertEquals("written", written.getJSONObject("data").getString("status"))

        val readBack = dispatchJson(tools, "clipboard.read")
        assertTrue(readBack.getBoolean("ok"))
        assertFalse(readBack.getBoolean("truncated"))
        assertEquals("你好 PhoneDSH 🚀", readBack.getJSONObject("data").getString("text"))

        // > 8 KiB multi-byte clipboard text truncates cleanly on code-point boundary with no U+FFFD
        val hugeClip = "中文😀".repeat(2000) // 2000 * 10 = 20,000 UTF-8 bytes
        cm.setPrimaryClip(ClipData.newPlainText("test", hugeClip))
        val truncatedRead = dispatchJson(tools, "clipboard.read")
        assertTrue(truncatedRead.getBoolean("ok"))
        assertTrue(truncatedRead.getBoolean("truncated"))
        val data = truncatedRead.getJSONObject("data")
        val returnedText = data.getString("text")
        assertEquals(PhoneToolEnvelope.utf8ByteSize(hugeClip), data.getInt("originalBytes"))
        assertEquals(PhoneToolEnvelope.utf8ByteSize(returnedText), data.getInt("returnedBytes"))
        assertTrue(data.getInt("returnedBytes") <= AndroidClipboardAndNotifyProvider.MAX_CLIPBOARD_BYTES)
        assertFalse(returnedText.contains('\uFFFD'))
    }

    @Test
    fun notifyLocalPostsNotificationWithChannelAndValidSmallIcon() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowNm = Shadows.shadowOf(nm)
        nm.cancelAll()

        val tools = buildTools(
            context = context,
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.NOTIFICATIONS),
                )
            },
        )

        val unconfirmed = dispatchJson(tools, "notify.local", """{"title":"Alert","body":"Done"}""")
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, unconfirmed.getJSONObject("error").getString("code"))

        val res = dispatchJson(
            tools,
            "notify.local",
            """{"confirmed":true,"title":"构建完成","body":"CAP-01 单元测试已通过","deepLink":"phonedsh://chat/1"}""",
        )
        assertTrue(res.getBoolean("ok"))
        val data = res.getJSONObject("data")
        assertEquals("delivered", data.getString("status"))
        assertEquals(AndroidClipboardAndNotifyProvider.NOTIFICATION_CHANNEL_ID, data.getString("channelId"))

        val channel = nm.getNotificationChannel(AndroidClipboardAndNotifyProvider.NOTIFICATION_CHANNEL_ID)
        assertNotNull("notification channel must be created", channel)
        val posted = shadowNm.allNotifications
        assertEquals(1, posted.size)
        assertEquals("phonedsh://chat/1", posted.first().extras.getString("deepLink"))
    }

    // -----------------------------------------------------------------------
    // 4. Location (Fine vs Coarse/Limited + GPS exclusion) & Motion Steps
    // -----------------------------------------------------------------------

    @Test
    fun locationSupportsFineAndCoarseLimitedScopeAndExcludesGpsWhenLimited() {
        // Pure provider selection check: scope=limited MUST exclude GPS_PROVIDER
        val limitedProviders = AndroidLocationAndMotionProvider.selectCandidateProviders(
            scope = AndroidPhoneCapabilityGate.SCOPE_LIMITED,
            accuracy = AndroidLocationAndMotionProvider.ACCURACY_PRECISE,
            sdkInt = 34,
            enabledProviders = setOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.FUSED_PROVIDER,
            ),
        )
        assertFalse("GPS_PROVIDER must never be selected in limited scope", LocationManager.GPS_PROVIDER in limitedProviders)
        assertEquals(listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER), limitedProviders)

        // When only GPS is enabled and scope is limited => empty (triggers unavailable instead of SecurityException)
        val limitedOnlyGps = AndroidLocationAndMotionProvider.selectCandidateProviders(
            scope = AndroidPhoneCapabilityGate.SCOPE_LIMITED,
            accuracy = AndroidLocationAndMotionProvider.ACCURACY_PRECISE,
            sdkInt = 30,
            enabledProviders = setOf(LocationManager.GPS_PROVIDER),
        )
        assertTrue(limitedOnlyGps.isEmpty())

        // Fine permission => scope="granted"
        val fineTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        granted = setOf(AndroidHostPermissions.ACCESS_FINE_LOCATION),
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.LOCATION),
                )
            },
        )
        val fineRes = dispatchJson(fineTools, "location.current", """{"accuracy":"precise"}""")
        assertTrue(fineRes.getBoolean("ok"))
        assertEquals("granted", fineRes.getString("scope"))
        assertEquals(31.2304, fineRes.getJSONObject("data").getDouble("lat"), 0.0001)

        // Coarse-only permission => scope="limited"
        val coarseTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        granted = setOf(AndroidHostPermissions.ACCESS_COARSE_LOCATION),
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.LOCATION),
                )
            },
        )
        val coarseRes = dispatchJson(coarseTools, "location.current", """{"accuracy":"precise"}""")
        assertTrue(coarseRes.getBoolean("ok"))
        assertEquals("limited", coarseRes.getString("scope"))
        assertEquals(LocationManager.NETWORK_PROVIDER, coarseRes.getJSONObject("data").getString("provider"))

        // Invalid accuracy => invalid_arguments
        val badAcc = dispatchJson(fineTools, "location.current", """{"accuracy":"pinpoint"}""")
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, badAcc.getJSONObject("error").getString("code"))
    }

    @Test
    fun motionStepsHandlesPositiveSnapshotTimeoutMissingSensorAndApi28Exemption() {
        val okTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(sdkInt = 28, stepCounterPresent = true),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.MOTION, PhoneCapability.LOCATION),
                )
            },
        )
        val okRes = dispatchJson(okTools, "motion.steps")
        assertTrue(okRes.getBoolean("ok"))
        assertEquals(4321L, okRes.getJSONObject("data").getLong("stepsSinceBoot"))

        // Timeout / null snapshot => no_data
        val timeoutTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.MOTION, PhoneCapability.LOCATION),
                )
            },
            locationAndMotion = AndroidLocationAndMotionProvider(
                locationFetcher = LocationFixFetcher { _, _, _ -> null },
                stepCounterReader = StepCounterReader { null },
            ),
        )
        assertEquals(
            PhoneToolEnvelope.CODE_NO_DATA,
            dispatchJson(timeoutTools, "motion.steps").getJSONObject("error").getString("code"),
        )
        assertEquals(
            PhoneToolEnvelope.CODE_UNAVAILABLE,
            dispatchJson(timeoutTools, "location.current").getJSONObject("error").getString("code"),
        )

        // Missing step counter hardware => unavailable
        val noSensorTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        granted = setOf(AndroidHostPermissions.ACTIVITY_RECOGNITION),
                        stepCounterPresent = false,
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.MOTION, PhoneCapability.LOCATION),
                )
            },
        )
        assertEquals(
            PhoneToolEnvelope.CODE_UNAVAILABLE,
            dispatchJson(noSensorTools, "motion.steps").getJSONObject("error").getString("code"),
        )
    }

    // -----------------------------------------------------------------------
    // 5. Contacts, Calendar, Photos (ContentResolver + Cursor close + Android 14 limited)
    // -----------------------------------------------------------------------

    @Test
    fun contactsGetSupportsMaskingRevealPaginationCursorBoundsAndClosesEveryCursor() {
        val createdCursors = ArrayList<CloseTrackingMatrixCursor>()
        val contactsProvider = RecordingContentProvider { uri, _, selection, selectionArgs, _ ->
            when (uri) {
                ContactsContract.Contacts.CONTENT_URI -> {
                    CloseTrackingMatrixCursor(
                        arrayOf(
                            ContactsContract.Contacts._ID,
                            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                        ),
                    ).apply {
                        val allRows = listOf(
                            arrayOf("2", "Bob"),
                            arrayOf("1", "Alice"),
                            arrayOf("3", "Charlie"),
                        )
                        val rows = if (selection == "${ContactsContract.Contacts._ID} = ?" && selectionArgs != null) {
                            val wanted = selectionArgs.firstOrNull()
                            allRows.filter { it[0] == wanted }
                        } else {
                            allRows
                        }
                        rows.forEach(::addRow)
                        createdCursors.add(this)
                    }
                }
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI -> {
                    CloseTrackingMatrixCursor(
                        arrayOf(
                            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                            ContactsContract.CommonDataKinds.Phone.NUMBER,
                        ),
                    ).apply {
                        addRow(arrayOf("1", "+86 138-0013-8000"))
                        addRow(arrayOf("2", "110"))
                        createdCursors.add(this)
                    }
                }
                ContactsContract.CommonDataKinds.Email.CONTENT_URI -> {
                    CloseTrackingMatrixCursor(
                        arrayOf(
                            ContactsContract.CommonDataKinds.Email.CONTACT_ID,
                            ContactsContract.CommonDataKinds.Email.ADDRESS,
                        ),
                    ).apply {
                        addRow(arrayOf("1", "alice@example.invalid"))
                        addRow(arrayOf("2", "bad-email"))
                        createdCursors.add(this)
                    }
                }
                else -> null
            }
        }
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, contactsProvider)

        val tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CONTACTS),
                )
            },
        )

        // Default masked paginated query (limit=2, cursor=0 => Alice, Bob; nextCursor=2, truncated=true)
        val page1 = dispatchJson(tools, "contacts.get", """{"query":"a","limit":2,"cursor":0}""")
        assertTrue(page1.getBoolean("ok"))
        assertEquals(2, page1.getInt("nextCursor"))
        assertTrue(page1.getBoolean("truncated"))
        val data1 = page1.getJSONObject("data")
        assertEquals(2, data1.getInt("count"))
        assertEquals(3, data1.getInt("total"))
        val alice = data1.getJSONArray("items").getJSONObject(0)
        assertEquals("Alice", alice.getString("name"))
        assertTrue(alice.getBoolean("masked"))
        assertEquals("***8000", alice.getJSONArray("phones").getString(0))
        assertEquals("a***@example.invalid", alice.getJSONArray("emails").getString(0))
        val bob = data1.getJSONArray("items").getJSONObject(1)
        assertEquals("***", bob.getJSONArray("phones").getString(0))
        assertEquals("***", bob.getJSONArray("emails").getString(0))

        // Parameterized SQL check: query used `?` placeholder and selectionArgs
        val primaryQuery = contactsProvider.queries.first()
        assertTrue(primaryQuery.selection?.contains("LIKE ?") == true)
        assertEquals(listOf("%a%"), primaryQuery.selectionArgs)

        // reveal=true returns unmasked values
        val revealed = dispatchJson(tools, "contacts.get", """{"id":"1","reveal":true}""")
        assertTrue(revealed.getBoolean("ok"))
        assertFalse(revealed.getJSONObject("data").getBoolean("masked"))
        assertEquals("+86 138-0013-8000", revealed.getJSONObject("data").getJSONArray("phones").getString(0))
        assertEquals("alice@example.invalid", revealed.getJSONObject("data").getJSONArray("emails").getString(0))

        // cursor == total returns empty page with nextCursor=null
        val atEnd = dispatchJson(tools, "contacts.get", """{"cursor":3,"limit":10}""")
        assertTrue(atEnd.getBoolean("ok"))
        assertEquals(0, atEnd.getJSONObject("data").getInt("count"))
        assertTrue(atEnd.isNull("nextCursor"))
        assertFalse(atEnd.getBoolean("truncated"))

        // cursor > total returns invalid_arguments
        val outOfBounds = dispatchJson(tools, "contacts.get", """{"cursor":4,"limit":10}""")
        assertFalse(outOfBounds.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, outOfBounds.getJSONObject("error").getString("code"))

        // Every single cursor opened (primary, phone, email) must be closed!
        assertTrue(createdCursors.isNotEmpty())
        assertTrue("all contacts cursors must be closed", createdCursors.all { it.isClosed && it.closeCount == 1 })
    }

    @Test
    fun emptyAndThrowingCursorsInContactsAndCalendarAlwaysCloseWithoutLeaks() {
        val tracked = ArrayList<CloseTrackingMatrixCursor>()
        val emptyContacts = RecordingContentProvider { _, _, _, _, _ ->
            CloseTrackingMatrixCursor(
                arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY),
            ).also { tracked.add(it) }
        }
        val throwingCalendar = RecordingContentProvider { _, _, _, _, _ ->
            CloseTrackingMatrixCursor(
                arrayOf(CalendarContract.Instances.EVENT_ID),
                throwOnMove = true,
            ).also { tracked.add(it) }
        }
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, emptyContacts)
        ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY, throwingCalendar)

        val tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CONTACTS, PhoneCapability.CALENDAR),
                )
            },
        )

        // Empty contacts cursor with cursor=0 succeeds and closes cursor
        val emptyOk = dispatchJson(tools, "contacts.get", """{"cursor":0}""")
        assertTrue(emptyOk.getBoolean("ok"))
        assertEquals(0, emptyOk.getJSONObject("data").getInt("total"))

        // Empty contacts with cursor=1 => invalid_arguments and cursor still closed
        val emptyOob = dispatchJson(tools, "contacts.get", """{"cursor":1}""")
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, emptyOob.getJSONObject("error").getString("code"))

        // Throwing calendar cursor => unavailable (no crash) and cursor STILL closed!
        val boom = dispatchJson(tools, "calendar.list")
        assertFalse(boom.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_UNAVAILABLE, boom.getJSONObject("error").getString("code"))

        assertEquals(3, tracked.size)
        assertTrue("empty and throwing cursors must all be closed", tracked.all { it.isClosed && it.closeCount == 1 })
    }

    @Test
    fun calendarListFiltersWindowAndCalendarsAndValidatesBounds() {
        val tracked = ArrayList<CloseTrackingMatrixCursor>()
        val calendarProvider = RecordingContentProvider { _, _, _, _, _ ->
            CloseTrackingMatrixCursor(
                arrayOf(
                    CalendarContract.Instances.EVENT_ID,
                    CalendarContract.Instances.TITLE,
                    CalendarContract.Instances.BEGIN,
                    CalendarContract.Instances.END,
                    CalendarContract.Instances.CALENDAR_ID,
                    CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Instances.ALL_DAY,
                    CalendarContract.Instances.EVENT_LOCATION,
                ),
            ).apply {
                addRow(arrayOf<Any>("e1", "Design Review", fixedNowMs + 3_600_000L, fixedNowMs + 7_200_000L, "cal-work", "Work", 0, "Room 402"))
                addRow(arrayOf<Any>("e2", "Dinner", fixedNowMs + 10_800_000L, fixedNowMs + 14_400_000L, "cal-home", "Personal", 0, "Home"))
                tracked.add(this)
            }
        }
        ShadowContentResolver.registerProviderInternal(CalendarContract.AUTHORITY, calendarProvider)

        val tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CALENDAR),
                )
            },
        )

        val res = dispatchJson(tools, "calendar.list", """{"calendars":["Work"],"limit":10}""")
        assertTrue(res.getBoolean("ok"))
        val items = res.getJSONObject("data").getJSONArray("items")
        assertEquals(1, items.length())
        assertEquals("Design Review", items.getJSONObject(0).getString("title"))
        assertEquals("Work", items.getJSONObject(0).getString("calendar"))
        assertEquals("Room 402", items.getJSONObject(0).getString("location"))
        assertTrue(tracked.all { it.isClosed })

        // Window > 366 days => invalid_arguments
        val tooWide = dispatchJson(
            tools,
            "calendar.list",
            """{"from":"2025-01-01T00:00:00Z","to":"2027-01-01T00:00:00Z"}""",
        )
        assertEquals(PhoneToolEnvelope.CODE_INVALID_ARGUMENTS, tooWide.getJSONObject("error").getString("code"))
    }

    @Test
    fun photosRecentAndSearchSupportAndroid14PartialGrantLimitedScopeAndTimestampUnits() {
        val tracked = ArrayList<CloseTrackingMatrixCursor>()
        val dateTakenMs = fixedNowMs - 2L * 86_400_000L // 2 days ago (ms)
        val dateAddedSec = (fixedNowMs - 5L * 86_400_000L) / 1000L // 5 days ago (seconds!)
        val mediaProvider = RecordingContentProvider { _, _, _, _, _ ->
            @Suppress("DEPRECATION")
            CloseTrackingMatrixCursor(
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.MIME_TYPE,
                    MediaStore.Images.Media.DATE_TAKEN,
                    MediaStore.Images.Media.DATE_ADDED,
                    MediaStore.Images.Media.DATE_MODIFIED,
                    MediaStore.Images.Media.WIDTH,
                    MediaStore.Images.Media.HEIGHT,
                    MediaStore.Images.Media.SIZE,
                ),
            ).apply {
                addRow(arrayOf<Any>(101L, "IMG_beach.jpg", "image/jpeg", dateTakenMs, dateAddedSec, dateAddedSec, 4032, 3024, 2_500_000L))
                // DATE_TAKEN = 0 => must fall back to DATE_ADDED * 1000 (ms)
                addRow(arrayOf<Any>(102L, "IMG_notes.png", "image/png", 0L, dateAddedSec, dateAddedSec, 1080, 1920, 420_000L))
                tracked.add(this)
            }
        }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, mediaProvider)

        // 1. Android 14 (API 34): READ_MEDIA_IMAGES denied, READ_MEDIA_VISUAL_USER_SELECTED granted => scope="limited"
        val partialTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        declared = setOf(
                            AndroidHostPermissions.READ_MEDIA_IMAGES,
                            AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED,
                        ),
                        granted = setOf(AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED),
                    ),
                    askedPermissions = setOf(AndroidHostPermissions.READ_MEDIA_IMAGES),
                    enabledCapabilities = setOf(PhoneCapability.PHOTOS),
                )
            },
        )
        val recent = dispatchJson(partialTools, "photos.recent", """{"days":10,"limit":10}""")
        assertTrue(recent.getBoolean("ok"))
        assertEquals("limited", recent.getString("scope"))
        val items = recent.getJSONObject("data").getJSONArray("items")
        assertEquals(2, items.length())
        assertEquals("IMG_beach.jpg", items.getJSONObject(0).getString("displayName"))
        assertEquals(PhoneToolEnvelope.iso8601(dateTakenMs), items.getJSONObject(0).getString("createdAt"))
        assertEquals("IMG_notes.png", items.getJSONObject(1).getString("displayName"))
        assertEquals(PhoneToolEnvelope.iso8601(dateAddedSec * 1000L), items.getJSONObject(1).getString("createdAt"))
        assertTrue(items.getJSONObject(0).getString("contentUri").endsWith("/101"))

        val search = dispatchJson(partialTools, "photos.search", """{"query":"beach"}""")
        assertTrue(search.getBoolean("ok"))
        assertEquals("limited", search.getString("scope"))
        assertTrue(mediaProvider.queries.last().selection?.contains("LIKE ?") == true)
        assertEquals(listOf("%beach%"), mediaProvider.queries.last().selectionArgs)
        assertTrue(tracked.all { it.isClosed })

        // 2. Android 14 partial grant with toggle OFF => still capability_disabled!
        val partialOff = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 34,
                        granted = setOf(AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED),
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = emptySet(),
                )
            },
        )
        assertEquals(
            PhoneToolEnvelope.CODE_CAPABILITY_DISABLED,
            dispatchJson(partialOff, "photos.recent").getJSONObject("error").getString("code"),
        )

        // 3. Android 13 (API 33) must NOT accept READ_MEDIA_VISUAL_USER_SELECTED
        val api33Tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 33,
                        declared = setOf(
                            AndroidHostPermissions.READ_MEDIA_IMAGES,
                            AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED,
                        ),
                        granted = setOf(AndroidPhoneToolRoutes.READ_MEDIA_VISUAL_USER_SELECTED),
                    ),
                    askedPermissions = setOf(AndroidHostPermissions.READ_MEDIA_IMAGES),
                    enabledCapabilities = setOf(PhoneCapability.PHOTOS),
                )
            },
        )
        assertEquals(
            PhoneToolEnvelope.CODE_PERMISSION_DENIED,
            dispatchJson(api33Tools, "photos.recent").getJSONObject("error").getString("code"),
        )

        // 4. Android 12 (API 32) uses READ_EXTERNAL_STORAGE
        val api32Tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = readings(
                        sdkInt = 32,
                        granted = setOf(AndroidHostPermissions.READ_EXTERNAL_STORAGE),
                    ),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.PHOTOS),
                )
            },
        )
        val api32Res = dispatchJson(api32Tools, "photos.recent")
        assertTrue(api32Res.getBoolean("ok"))
        assertEquals("granted", api32Res.getString("scope"))
    }

    // -----------------------------------------------------------------------
    // 6. Network Browse, SecurityException safety net, Cancellation, 256 KiB cap
    // -----------------------------------------------------------------------

    @Test
    fun networkBrowseReturnsDiscoveredServicesAndHandlesNoWifiCleanly() {
        val tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.LOCAL_NETWORK),
                )
            },
        )
        val ok = dispatchJson(tools, "network.browse", """{"timeoutMs":1500}""")
        assertTrue(ok.getBoolean("ok"))
        assertEquals("ok", ok.getJSONObject("data").getString("status"))
        assertEquals(1, ok.getJSONObject("data").getInt("count"))
        assertEquals("Studio Mac", ok.getJSONObject("data").getJSONArray("items").getJSONObject(0).getString("name"))

        val noWifiTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.LOCAL_NETWORK),
                )
            },
            localNetwork = AndroidLocalNetworkProvider(
                runner = LocalNetworkBrowseRunner {
                    LocalNetworkBrowseResult(
                        status = AndroidLocalNetworkProvider.STATUS_NO_WIFI,
                        detail = "no wifi",
                        items = emptyList(),
                    )
                },
            ),
        )
        val noWifi = dispatchJson(noWifiTools, "network.browse", """{"duration":2}""")
        assertTrue(noWifi.getBoolean("ok"))
        assertEquals("no_wifi", noWifi.getJSONObject("data").getString("status"))
        assertEquals(0, noWifi.getJSONObject("data").getInt("count"))
    }

    @Test
    fun securityExceptionMapsToPermissionDeniedAndCancellationPropagates() {
        val secTools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.LOCATION, PhoneCapability.MOTION),
                )
            },
            locationAndMotion = AndroidLocationAndMotionProvider(
                locationFetcher = LocationFixFetcher { _, _, _ -> throw SecurityException("revoked mid-flight") },
                stepCounterReader = StepCounterReader { throw CancellationException("cancelled") },
            ),
        )

        val secRes = dispatchJson(secTools, "location.current")
        assertFalse(secRes.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_PERMISSION_DENIED, secRes.getJSONObject("error").getString("code"))
        assertEquals("location", secRes.getJSONObject("error").getString("capability"))

        try {
            runBlocking { secTools.dispatch("motion.steps", "{}") }
            fail("CancellationException must propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun oversizedToolPayloadReturnsResultTooLargeRetryableEnvelope() {
        // Generate 50 contacts each with a 6 KB name => > 256 KiB UTF-8 envelope
        val bigProvider = RecordingContentProvider { uri, _, _, _, _ ->
            when (uri) {
                ContactsContract.Contacts.CONTENT_URI -> {
                    CloseTrackingMatrixCursor(
                        arrayOf(
                            ContactsContract.Contacts._ID,
                            ContactsContract.Contacts.DISPLAY_NAME_PRIMARY,
                        ),
                    ).apply {
                        val giantName = "联系人".repeat(2_200) // ~19.8 KB UTF-8 each
                        for (i in 1..20) {
                            addRow(arrayOf(i.toString(), "$giantName-$i"))
                        }
                    }
                }
                else -> CloseTrackingMatrixCursor(arrayOf("contact_id", "data1"))
            }
        }
        ShadowContentResolver.registerProviderInternal(ContactsContract.AUTHORITY, bigProvider)

        val tools = buildTools(
            snapshotProvider = PhonePermissionSnapshotProvider {
                PhonePermissionSnapshot(
                    readings = allGrantedReadings(),
                    askedPermissions = emptySet(),
                    enabledCapabilities = setOf(PhoneCapability.CONTACTS),
                )
            },
        )

        val res = dispatchJson(tools, "contacts.get", """{"limit":20}""")
        assertFalse(res.getBoolean("ok"))
        val err = res.getJSONObject("error")
        assertEquals(PhoneToolEnvelope.CODE_RESULT_TOO_LARGE, err.getString("code"))
        assertTrue(err.getBoolean("retryable"))
        assertTrue(PhoneToolEnvelope.utf8ByteSize(res.toString()) <= PhoneToolEnvelope.MAXIMUM_BYTES)

        // Unknown tool => unknown_tool
        val unknown = dispatchJson(tools, "nonexistent.tool")
        assertFalse(unknown.getBoolean("ok"))
        assertEquals(PhoneToolEnvelope.CODE_UNKNOWN_TOOL, unknown.getJSONObject("error").getString("code"))
    }
}
