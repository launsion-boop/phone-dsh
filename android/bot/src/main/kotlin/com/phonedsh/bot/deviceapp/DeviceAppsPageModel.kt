// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import java.util.Locale

/** One rendered row on the native 「设备应用」 page (`device-app.md` §13). */
public data class DeviceAppsRow(
    public val id: String,
    public val title: String,
    public val detail: String? = null,
    public val running: Boolean = false,
)

public sealed interface DeviceAppsInfoResult {
    public data class Reply(public val result: JsonValue) : DeviceAppsInfoResult

    public data class Failed(public val code: String) : DeviceAppsInfoResult
}

/** Injected user-origin Link operations for [DeviceAppsPageModel]. */
public class DeviceAppsLink(
    public val connected: suspend () -> Boolean,
    public val info: suspend () -> DeviceAppsInfoResult,
    public val run: suspend (name: String) -> String?,
    public val stop: suspend () -> String?,
    public val remove: suspend (name: String) -> String?,
)

/**
 * Pure JVM state machine for the native 「设备应用」 page (`device-app.md` §13).
 * No Android/Compose dependency; UI renders [state].
 */
public class DeviceAppsPageModel(
    private val link: DeviceAppsLink,
) {
    public sealed interface Phase {
        public data object Loading : Phase

        public data object NotConnected : Phase

        public data class Failed(public val message: String) : Phase

        public data object Ready : Phase
    }

    public data class Banner(
        public val text: String,
        public val isError: Boolean,
    )

    public data class Known(
        public val title: String,
        public val version: Int?,
    )

    public data class ParseResult(
        public val rows: List<DeviceAppsRow>,
        public val freeBytes: Int?,
        public val known: Map<String, Known>,
    )

    public var phase: Phase = Phase.Loading
        private set

    public var rows: List<DeviceAppsRow> = emptyList()
        private set

    public var freeSpace: String? = null
        private set

    public var banner: Banner? = null
        private set

    public var busy: Boolean = false
        private set

    public var busyRowId: String? = null
        private set

    public var pendingDelete: DeviceAppsRow? = null

    private var known: Map<String, Known> = emptyMap()

    public val runningRow: DeviceAppsRow?
        get() = rows.firstOrNull { it.running }

    public val listRows: List<DeviceAppsRow>
        get() {
            val running = runningRow ?: return rows
            return rows.filter { it.id != running.id }
        }

    public suspend fun refresh() {
        if (busy) return
        busy = true
        try {
            load()
        } finally {
            busy = false
        }
    }

    private suspend fun load() {
        if (!link.connected()) {
            phase = Phase.NotConnected
            rows = emptyList()
            freeSpace = null
            return
        }
        when (val result = link.info()) {
            is DeviceAppsInfoResult.Failed -> {
                val sentence = DeviceAppCustomerText.listSentence(result.code)
                if (rows.isEmpty()) {
                    phase = Phase.Failed(sentence)
                } else {
                    banner = Banner(text = sentence, isError = true)
                }
            }
            is DeviceAppsInfoResult.Reply -> {
                val parsed = parse(result.result, known = known)
                known = parsed.known
                rows = parsed.rows
                freeSpace = parsed.freeBytes?.let(::freeSpaceText)
                phase = Phase.Ready
            }
        }
    }

    public suspend fun open(row: DeviceAppsRow) {
        act(row) {
            val code = link.run(row.id)
            if (code != null) {
                Banner(text = DeviceAppCustomerText.runSentence(code), isError = true)
            } else {
                Banner(text = DeviceAppCustomerText.opened(row.title), isError = false)
            }
        }
    }

    public suspend fun stop(row: DeviceAppsRow) {
        act(row) {
            val code = link.stop()
            if (code != null) {
                Banner(text = DeviceAppCustomerText.stopSentence(code), isError = true)
            } else {
                Banner(text = DeviceAppCustomerText.stopped(row.title), isError = false)
            }
        }
    }

    public fun requestDelete(row: DeviceAppsRow) {
        pendingDelete = row
    }

    public fun cancelDelete() {
        pendingDelete = null
    }

    public suspend fun confirmDelete() {
        val row = pendingDelete ?: return
        pendingDelete = null
        act(row) {
            if (row.running) {
                val stopCode = link.stop()
                if (stopCode != null) {
                    val mapped = if (stopCode == "device_not_connected") stopCode else "stop_failed"
                    return@act Banner(text = DeviceAppCustomerText.removeSentence(mapped), isError = true)
                }
            }
            val code = link.remove(row.id)
            if (code != null) {
                Banner(text = DeviceAppCustomerText.removeSentence(code), isError = true)
            } else {
                Banner(text = DeviceAppCustomerText.deleted(row.title), isError = false)
            }
        }
    }

    private suspend fun act(row: DeviceAppsRow, work: suspend () -> Banner) {
        if (busy) return
        busy = true
        busyRowId = row.id
        banner = null
        try {
            if (!link.connected()) {
                phase = Phase.NotConnected
                banner = Banner(text = DeviceAppCustomerText.PAGE_NOT_CONNECTED, isError = true)
                return
            }
            val result = work()
            load()
            banner = result
        } finally {
            busy = false
            busyRowId = null
        }
    }

    public fun dismissBanner() {
        banner = null
    }

    public companion object {
        public val REQUIRED_TOOLS: List<String> = listOf(
            "app.info",
            "app.begin",
            "app.put",
            "app.abort",
            "app.commit",
            "app.run",
            "app.stop",
            "app.remove",
        )

        /** `device-app.md` §13.1 sRGB palette (`0xRRGGBB`), shared with device home screen. */
        public val ICON_PALETTE: List<Long> = listOf(
            0x5856D6L,
            0x0FA3B1L,
            0xE8890CL,
            0xE5366BL,
            0x1E7BF0L,
            0xA04FD6L,
            0x9C7A52L,
            0x7F8F1AL,
        )

        public fun isDeviceAppTarget(tools: List<String>): Boolean {
            val have = tools.toHashSet()
            return REQUIRED_TOOLS.all { it in have }
        }

        public fun freeSpaceText(bytes: Int): String {
            val value = maxOf(0, bytes)
            return if (value >= 1_048_576) {
                String.format(Locale.US, "设备剩余空间约 %.1f MB", value / 1_048_576.0)
            } else {
                "设备剩余空间约 ${maxOf(1, value / 1024)} KB"
            }
        }

        public fun parse(result: JsonValue, known: Map<String, Known> = emptyMap()): ParseResult {
            val root = result as? JsonObject
            val apps = (root?.members?.get("apps") as? JsonArray)?.values.orEmpty()
            data class Raw(val name: String, val title: String, val version: Int?, val running: Boolean)
            val remembered = LinkedHashMap(known)
            val raws = ArrayList<Raw>(apps.size)
            for (item in apps) {
                val obj = (item as? JsonObject)?.members ?: continue
                val name = (obj["name"] as? JsonString)?.value?.takeIf { it.isNotEmpty() } ?: continue
                val shownName = DeviceAppToolEffects.display(name, max = 40)
                val title = DeviceAppToolEffects.display((obj["title"] as? JsonString)?.value.orEmpty(), max = 40)
                val version = (obj["version"] as? JsonNumber)?.asLongOrNull()?.toInt()
                val digest = (obj["digest"] as? JsonString)?.value.orEmpty()
                val running = (obj["running"] as? JsonBool)?.value == true
                val degraded = (title.isEmpty() || title == shownName) && (version ?: 0) == 0 && digest.isEmpty()
                val old = known[name]
                if (degraded && old != null && old.title != shownName) {
                    raws.add(Raw(name = name, title = old.title, version = old.version, running = running))
                } else {
                    val resolvedTitle = title.ifEmpty { shownName }
                    remembered[name] = Known(title = resolvedTitle, version = version)
                    raws.add(Raw(name = name, title = resolvedTitle, version = version, running = running))
                }
            }
            val titleCounts = HashMap<String, Int>()
            for (raw in raws) {
                titleCounts[raw.title] = (titleCounts[raw.title] ?: 0) + 1
            }
            val rows = raws.map { raw ->
                val detail = if ((titleCounts[raw.title] ?: 0) > 1) {
                    val safeName = DeviceAppToolEffects.display(raw.name, max = 40)
                    if (raw.version != null) "版本 ${raw.version}（$safeName）" else "名称 $safeName"
                } else {
                    null
                }
                DeviceAppsRow(id = raw.name, title = raw.title, detail = detail, running = raw.running)
            }
            val freeBytes = (root?.members?.get("free_bytes") as? JsonNumber)?.asLongOrNull()?.toInt()
            return ParseResult(rows = rows, freeBytes = freeBytes, known = remembered)
        }

        public fun deviceName(name: String): String {
            val shown = DeviceAppToolEffects.display(name, max = 40)
            return shown.ifEmpty { DeviceAppCustomerText.UNKNOWN_DEVICE }
        }

        /**
         * §13.1 glyph: first Unicode code point after leading U+0020 / U+3000;
         * ASCII `a..z` uppercased, nothing else case-mapped; `"?"` if empty/all-space.
         */
        public fun iconGlyph(title: String): String {
            var i = 0
            while (i < title.length) {
                val cp = title.codePointAt(i)
                i += Character.charCount(cp)
                if (cp == 0x20 || cp == 0x3000) continue
                val mapped = if (cp in 'a'.code..'z'.code) cp - 32 else cp
                return String(Character.toChars(mapped))
            }
            return "?"
        }

        /** §13.1 tint in `0 until count`: FNV-1a-32 over UTF-8 bytes of [name]. */
        public fun iconTint(name: String, count: Int): Int {
            if (count <= 0) return 0
            var hash: Long = 2_166_136_261L
            for (byte in name.toByteArray(Charsets.UTF_8)) {
                hash = ((hash xor (byte.toLong() and 0xFFL)) * 16_777_619L) and 0xFFFFFFFFL
            }
            return (hash % count.toLong()).toInt()
        }
    }
}
