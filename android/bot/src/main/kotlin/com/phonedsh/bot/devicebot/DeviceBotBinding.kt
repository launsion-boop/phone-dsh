// SPDX-License-Identifier: MIT
package com.phonedsh.bot.devicebot

import java.text.Normalizer
import java.util.Locale

/**
 * `device-bot-v1` (`spec/device/v1/device-bot.md`): key space (§3).
 * A key is derived once from the device class and never edited afterwards.
 * An input that does not fit its row has no key (`null`) and creates nothing.
 */
public object DeviceBotKey {
    public const val LEGACY_TONOLINK_PREFIX: String = "tonolink:"
    public const val ANDROID_TV_PREFIX: String = "adb:tv:"
    public const val METALIO_PREFIX: String = "metalio:"

    /** Link device: lowercase `device_id` as listed by `tools/list`, no prefix, no `:`. */
    public fun link(deviceId: String): String? {
        val value = deviceId.lowercase(Locale.ROOT)
        return if (value.isEmpty() || value.contains(':')) null else value
    }

    /** Standard GATT: `gatt:` + lowercase peripheral UUID (8-4-4-4-12). */
    public fun gatt(peripheralUuid: String): String? {
        val value = peripheralUuid.lowercase(Locale.ROOT)
        return if (isUuid(value)) "gatt:$value" else null
    }

    /** LAN MCP: `lan:` + canonical host, plus `:<port>` unless port is 443. */
    public fun lan(host: String, port: Int): String? {
        if (!DeviceBotText.isCanonicalHost(host) || port !in 1..65535) return null
        return "lan:$host" + if (port == 443) "" else ":$port"
    }

    /** TonoLink board (legacy): `tonolink:` + lowercase BLE name. */
    public fun tonolink(bleName: String): String? {
        val value = bleName.lowercase(Locale.ROOT)
        return if (value.isEmpty()) null else LEGACY_TONOLINK_PREFIX + value
    }

    /** `xiaozhi-firmware-v1` §4: `xiaozhi:` + canonical lowercase `aa:bb:cc:dd:ee:ff`. */
    public fun xiaozhi(mac: String): String? =
        if (isCanonicalMac(mac)) "xiaozhi:$mac" else null

    /**
     * Legacy constant key for a single LAN ADB Android TV / device.
     * Per-device keys use [androidTv]; the first device migrates this legacy alias automatically.
     */
    public const val ANDROID_TV: String = "adb:tv"

    /** Per-device Android TV key: `adb:tv:` + normalized device identifier. */
    public fun androidTv(deviceId: String): String? {
        val normalized = normalizeScopedDeviceId(deviceId) ?: return null
        return ANDROID_TV_PREFIX + normalized
    }

    /** True for the legacy [ANDROID_TV] key or any scoped `adb:tv:<id>` key. */
    public fun isAndroidTvKey(key: String): Boolean =
        key == ANDROID_TV || (key.startsWith(ANDROID_TV_PREFIX) && key.length > ANDROID_TV_PREFIX.length)

    /** Returns the normalized device id suffix after `adb:tv:`, or `null` for legacy/other keys. */
    public fun androidTvDeviceId(inKey: String): String? {
        if (!inKey.startsWith(ANDROID_TV_PREFIX)) return null
        val suffix = inKey.substring(ANDROID_TV_PREFIX.length)
        return suffix.ifEmpty { null }
    }

    /** `metalio-elf-app-v1` §2: legacy constant key for a single Metalio E-Ink 4 Plus. */
    public const val METALIO: String = "metalio:eink4plus"

    /** Per-device Metalio E-Ink 4 Plus key: `metalio:` + normalized device identifier. */
    public fun metalio(deviceId: String): String? {
        val normalized = normalizeScopedDeviceId(deviceId) ?: return null
        return METALIO_PREFIX + normalized
    }

    /** True for the legacy [METALIO] key or any scoped `metalio:<id>` key. */
    public fun isMetalioKey(key: String): Boolean =
        key == METALIO || (key.startsWith(METALIO_PREFIX) && key.length > METALIO_PREFIX.length)

    /** Returns the normalized device id suffix after `metalio:` when [inKey] is not the legacy [METALIO] constant. */
    public fun metalioDeviceId(inKey: String): String? {
        if (inKey == METALIO || !inKey.startsWith(METALIO_PREFIX)) return null
        val suffix = inKey.substring(METALIO_PREFIX.length)
        return suffix.ifEmpty { null }
    }

    /** Lowercase ASCII key segment: trim, map other characters to `-`, collapse and trim dashes. */
    private fun normalizeScopedDeviceId(raw: String): String? {
        val lowered = raw.trim().lowercase(Locale.ROOT)
        if (lowered.isEmpty()) return null
        val sb = StringBuilder(lowered.length)
        var lastWasDash = false
        for (ch in lowered) {
            val allowed = (ch in 'a'..'z') || (ch in '0'..'9') || ch == '.' || ch == '_' || ch == '-'
            if (allowed) {
                if (ch == '-') {
                    if (!lastWasDash && sb.isNotEmpty()) {
                        sb.append('-')
                        lastWasDash = true
                    }
                } else {
                    sb.append(ch)
                    lastWasDash = false
                }
            } else if (!lastWasDash && sb.isNotEmpty()) {
                sb.append('-')
                lastWasDash = true
            }
        }
        val trimmed = sb.toString().trim('-')
        return trimmed.ifEmpty { null }
    }

    /** Lowercase `aa:bb:cc:dd:ee:ff`, six hex pairs separated by `:`. */
    public fun isCanonicalMac(value: String): Boolean {
        val cps = DeviceBotText.codePointsOf(value)
        if (cps.size != 17) return false
        for (i in cps.indices) {
            val cp = cps[i]
            if (i % 3 == 2) {
                if (cp != ':'.code) return false
            } else if (!DeviceBotText.isLowerHex(cp)) {
                return false
            }
        }
        return true
    }

    /** The BLE name inside a legacy `tonolink:` key; `null` for any other key. */
    public fun tonolinkName(inKey: String): String? =
        if (inKey.startsWith(LEGACY_TONOLINK_PREFIX)) inKey.substring(LEGACY_TONOLINK_PREFIX.length) else null

    private fun isUuid(value: String): Boolean {
        val cps = DeviceBotText.codePointsOf(value)
        if (cps.size != 36) return false
        for (i in cps.indices) {
            val cp = cps[i]
            if (i == 8 || i == 13 || i == 18 || i == 23) {
                if (cp != '-'.code) return false
            } else if (!DeviceBotText.isLowerHex(cp)) {
                return false
            }
        }
        return true
    }
}

/**
 * `device-bot-v1` §5: Bot name sanitization and fixed prompt-injection-safe
 * description templates. No device-reported free text reaches any description.
 */
public object DeviceBotText {
    public const val NAME_MAX_SCALARS: Int = 60
    public const val HARDWARE_SUFFIX_MAX_SCALARS: Int = 16
    public const val FALLBACK_NAME: String = "设备助手"
    public const val BOARD_NAME: String = "小智Link"
    public const val BOARD_DESCRIPTION: String =
        "负责通过小智 Link 协助操作这台 iPhone 与调节板子灯效；对板子说「你好小智」时会唤醒这个设备助手。"

    /** Hardware-suffixed Bot name for an Android TV / LAN ADB device. */
    public fun androidTvName(deviceLabel: String?): String {
        val raw = deviceLabel?.trim().orEmpty()
        if (raw.isEmpty() || raw == ANDROID_TV_RAW_NAME) return ANDROID_TV_RAW_NAME
        val suffix = hardwareSuffix(raw)
        return if (suffix != null && suffix != ANDROID_TV_RAW_NAME) {
            "$ANDROID_TV_RAW_NAME-$suffix"
        } else {
            ANDROID_TV_RAW_NAME
        }
    }

    /** Android TV / LAN ADB Device Bot: raw name passed through [name]. */
    public const val ANDROID_TV_RAW_NAME: String = "Android 电视"

    /** Android TV / LAN ADB Device Bot: fixed description; no device-supplied text enters it. */
    public const val ANDROID_TV_DESCRIPTION: String =
        "管理一台通过局域网 ADB 连接的 Android 电视或设备：可以截屏、查看界面、列出/启动/安装/卸载应用、按键遥控、点按滑动、输入文字、执行 ADB Shell 命令；还能一键安装 PlayOnTV 玩体感游戏、开发电视应用，并帮你关掉电视里的广告应用。"

    /** `metalio-elf-app-v1` §2: raw name passed through [name]. */
    public const val METALIO_RAW_NAME: String = "Metalio 墨水屏"

    /** `metalio-elf-app-v1` §2: fixed description; no device-supplied text enters it. */
    public const val METALIO_DESCRIPTION: String =
        "管理一台 Metalio E-Ink 4 Plus（ESP32-S31，4.7 寸墨水屏）：可以通过对话编写 C 语言原生应用、在手机本地编译（RISC-V ilp32f）并无线安装、查看或删除应用。安装和删除前都会先问你确认。"

    private val KNOWN_HARDWARE_PREFIXES: List<String> = listOf(
        "xiaozhi link",
        "xiaozhilink",
        "phoneagent",
        "小智 link",
        "小智link",
        "tonolink",
        "xiaozhi",
        "pdsh",
        "小智",
    )

    /**
     * Extracts a clean short hardware suffix for 1-device-1-Bot naming
     * (e.g. `"PhoneAgent-7356"` → `"7356"`, `"TonoLink_9A02"` → `"9A02"`,
     * canonical MAC `"aa:bb:cc:dd:ee:ff"` → `"EEFF"`, or a sanitized model/label up to 16 scalars).
     */
    public fun hardwareSuffix(raw: String): String? {
        val cleaned = sanitizeSingleLine(raw)
        if (cleaned.isEmpty()) return null

        val colonMac = cleaned.lowercase(Locale.ROOT).replace('-', ':')
        if (DeviceBotKey.isCanonicalMac(colonMac)) {
            return colonMac.takeLast(5).replace(":", "").uppercase(Locale.ROOT)
        }

        val stripped = stripKnownHardwarePrefix(cleaned)
        val candidate = when {
            stripped != null -> stripped
            cleaned.endsWith(":5555") && cleaned.length > 5 -> cleaned.dropLast(5)
            else -> cleaned
        }

        val trimmed = candidate.trim { it == ' ' || it == '-' || it == '_' || it == ':' || it == '/' }
        if (trimmed.isEmpty()) return null

        val cps = codePointsOf(trimmed)
        val clipped = if (cps.size > HARDWARE_SUFFIX_MAX_SCALARS) {
            cps.subList(0, HARDWARE_SUFFIX_MAX_SCALARS)
        } else {
            cps
        }
        val result = stringFromCodePoints(trimSpaces(clipped)).trim('-', '_', ':', '/')
        return result.ifEmpty { null }
    }

    /** Hardware-suffixed Bot name for a Xiaozhi Link / TonoLink board (e.g. `"小智Link-7356"`). */
    public fun boardName(bleName: String): String {
        val suffix = hardwareSuffix(bleName)
        return if (suffix != null) "$BOARD_NAME-$suffix" else BOARD_NAME
    }

    /** Hardware-suffixed Bot name for a Metalio E-Ink 4 Plus (e.g. `"Metalio 墨水屏-2CC6"`). */
    public fun metalioName(deviceLabel: String?): String {
        val raw = deviceLabel?.trim().orEmpty()
        if (raw.isEmpty() || raw.equals(METALIO_RAW_NAME, ignoreCase = true)) return METALIO_RAW_NAME
        val suffix = hardwareSuffix(raw)
        return if (suffix != null && !suffix.equals(METALIO_RAW_NAME, ignoreCase = true)) {
            "$METALIO_RAW_NAME-$suffix"
        } else {
            METALIO_RAW_NAME
        }
    }

    private fun stripKnownHardwarePrefix(cleaned: String): String? {
        val lower = cleaned.lowercase(Locale.ROOT).replace('-', ' ').replace('_', ' ')
        for (prefix in KNOWN_HARDWARE_PREFIXES) {
            if (!lower.startsWith(prefix)) continue
            if (cleaned.length == prefix.length) return ""
            val next = cleaned[prefix.length]
            if (next == '-' || next == '_' || next == ':' || next == ' ' || next == '/') {
                return cleaned.substring(prefix.length)
            }
        }
        return null
    }

    private fun sanitizeSingleLine(raw: String): String {
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val filtered = ArrayList<Int>(nfc.length)
        var lastWasSpace = false
        var i = 0
        while (i < nfc.length) {
            val cp = nfc.codePointAt(i)
            i += Character.charCount(cp)
            val mapped = when (Character.getType(cp).toByte()) {
                Character.FORMAT -> continue
                Character.CONTROL,
                Character.LINE_SEPARATOR,
                Character.PARAGRAPH_SEPARATOR,
                Character.SPACE_SEPARATOR,
                -> ' '.code
                else -> cp
            }
            if (mapped == ' '.code) {
                if (lastWasSpace) continue
                lastWasSpace = true
            } else {
                lastWasSpace = false
            }
            filtered.add(mapped)
        }
        return stringFromCodePoints(trimSpaces(filtered))
    }

    /** Fixed GATT label order; other profile names are ignored. */
    public val GATT_LABELS: List<Pair<String, String>> = listOf(
        "battery" to "电池",
        "temperature" to "温度",
        "humidity" to "湿度",
        "manufacturer" to "厂商",
        "model" to "型号",
        "alert" to "提醒",
    )

    public val DEVICE_APP_TOOLS: Set<String> = setOf(
        "app.info",
        "app.begin",
        "app.put",
        "app.abort",
        "app.commit",
        "app.run",
        "app.stop",
        "app.remove",
    )

    public const val DEVICE_APP_LINK_DESCRIPTION: String =
        "管理一台设备，可以帮你写小应用装到设备上（比如计时器、计数器）。装之前会先问你。"

    /** Steps 1-5 of §5 without the collision suffix. */
    public fun sanitizedName(raw: String): String {
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val filtered = ArrayList<Int>(nfc.length)
        var lastWasSpace = false
        var i = 0
        while (i < nfc.length) {
            val cp = nfc.codePointAt(i)
            i += Character.charCount(cp)
            val mapped = when (Character.getType(cp).toByte()) {
                Character.FORMAT -> continue
                Character.CONTROL,
                Character.LINE_SEPARATOR,
                Character.PARAGRAPH_SEPARATOR,
                Character.SPACE_SEPARATOR,
                -> ' '.code
                else -> cp
            }
            if (mapped == ' '.code) {
                if (lastWasSpace) continue
                lastWasSpace = true
            } else {
                lastWasSpace = false
            }
            filtered.add(mapped)
        }
        val trimmed = trimSpaces(filtered)
        val clipped = if (trimmed.size > NAME_MAX_SCALARS) trimmed.subList(0, NAME_MAX_SCALARS) else trimmed
        val text = trimSpaces(clipped)
        val name = stringFromCodePoints(text)
        return if (text.isEmpty() || isTechnicalId(name)) FALLBACK_NAME else name
    }

    /**
     * §5 step 5: technical IDs fall back to [FALLBACK_NAME]:
     * - starts with `PDSH-` (ASCII case-insensitive)
     * - 4+ ASCII hex digits only
     * - MAC-like `XX:XX:XX...` / `XX-XX-XX...` (3+ hex pairs)
     */
    public fun isTechnicalId(name: String): Boolean {
        val cps = codePointsOf(name)
        if (cps.size >= 5) {
            val prefix = buildString(5) {
                for (k in 0 until 5) {
                    val cp = cps[k]
                    val lower = if (cp in 'A'.code..'Z'.code) cp + 32 else cp
                    appendCodePoint(lower)
                }
            }
            if (prefix == "pdsh-") return true
        }
        if (cps.size >= 4 && cps.all(::isAsciiHex)) return true
        if (cps.size >= 8 && (cps.size + 1) % 3 == 0) {
            var macLike = true
            for (i in cps.indices) {
                val cp = cps[i]
                if (i % 3 == 2) {
                    if (cp != ':'.code && cp != '-'.code) {
                        macLike = false
                        break
                    }
                } else if (!isAsciiHex(cp)) {
                    macLike = false
                    break
                }
            }
            if (macLike) return true
        }
        return false
    }

    /**
     * Full name: sanitized, then ` 2`, ` 3`... (smallest free number >= 2) on
     * collision with [rosterNames]; the base is shortened by code points so the
     * whole stays within 60 Unicode code points.
     */
    public fun name(raw: String, rosterNames: List<String>): String {
        val base = sanitizedName(raw)
        val taken = rosterNames.toHashSet()
        if (base !in taken) return base
        val baseCps = codePointsOf(base)
        var number = 2
        while (true) {
            val suffix = " $number"
            val room = maxOf(0, NAME_MAX_SCALARS - suffix.length)
            val prefix = if (baseCps.size > room) baseCps.subList(0, room) else baseCps
            val candidate = stringFromCodePoints(trimSpaces(prefix)) + suffix
            if (candidate !in taken) return candidate
            number++
        }
    }

    public fun linkDescription(tools: List<String>): String {
        if (tools.containsAll(DEVICE_APP_TOOLS)) return DEVICE_APP_LINK_DESCRIPTION
        val seen = LinkedHashSet<String>()
        val listed = ArrayList<String>(8)
        for (tool in tools) {
            if (isToolName(tool) && seen.add(tool)) {
                listed.add(tool)
                if (listed.size == 8) break
            }
        }
        return "管理一台通过 Link 连接的设备。" +
            if (listed.isEmpty()) "" else "可用工具：" + listed.joinToString("、") + "。"
    }

    public fun gattDescription(profiles: List<String>): String {
        val granted = profiles.toHashSet()
        val labels = GATT_LABELS.filter { it.first in granted }.map { it.second }
        return "管理一台标准蓝牙设备。" +
            if (labels.isEmpty()) "" else "已授权：" + labels.joinToString("、") + "。"
    }

    public fun lanDescription(host: String): String =
        "管理一台局域网设备" + (if (isCanonicalHost(host)) "（$host）" else "") + "。"

    public fun xiaozhiRawName(mac: String): String? {
        if (!DeviceBotKey.isCanonicalMac(mac)) return null
        return "小智 " + mac.takeLast(5).replace(":", "").uppercase(Locale.ROOT)
    }

    public fun xiaozhiDescription(mac: String): String? {
        if (!DeviceBotKey.isCanonicalMac(mac)) return null
        return "管理一台小智设备（$mac）：可以导出和修改固件源码、在这台 iPhone 上编译，并通过 Wi-Fi 刷入新固件。刷入前会先问你。"
    }

    /** `^[a-z0-9_.-]{1,64}$`, strict (no trailing-newline allowance). */
    public fun isToolName(value: String): Boolean {
        val cps = codePointsOf(value)
        if (cps.size !in 1..64) return false
        return cps.all { isLowerAlnum(it) || it == '_'.code || it == '.'.code || it == '-'.code }
    }

    /** `^[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?$`, strict. */
    public fun isCanonicalHost(value: String): Boolean {
        val cps = codePointsOf(value)
        if (cps.size !in 1..253) return false
        if (!isLowerAlnum(cps.first()) || !isLowerAlnum(cps.last())) return false
        return cps.all { isLowerAlnum(it) || it == '.'.code || it == '-'.code }
    }

    internal fun isLowerAlnum(cp: Int): Boolean =
        (cp in 0x61..0x7A) || (cp in 0x30..0x39)

    internal fun isLowerHex(cp: Int): Boolean =
        (cp in 0x61..0x66) || (cp in 0x30..0x39)

    private fun isAsciiHex(cp: Int): Boolean =
        isLowerHex(cp) || (cp in 0x41..0x46)

    internal fun codePointsOf(text: String): List<Int> {
        val result = ArrayList<Int>(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            result.add(cp)
            i += Character.charCount(cp)
        }
        return result
    }

    private fun trimSpaces(cps: List<Int>): List<Int> {
        var start = 0
        var end = cps.size
        while (start < end && cps[start] == ' '.code) start++
        while (end > start && cps[end - 1] == ' '.code) end--
        return if (start == 0 && end == cps.size) cps else cps.subList(start, end)
    }

    private fun stringFromCodePoints(cps: List<Int>): String {
        val sb = StringBuilder(cps.size)
        for (cp in cps) sb.appendCodePoint(cp)
        return sb.toString()
    }
}

/** §6 state: the two persisted maps plus the facts the decision reads. */
public data class DeviceBotState(
    public val bindings: Map<String, String> = emptyMap(),
    public val intents: Map<String, String> = emptyMap(),
    public val roster: Set<String> = emptySet(),
    /** creation id to Bot id, from durable `teammate.created` rows. */
    public val created: Map<String, String> = emptyMap(),
)

public sealed interface DeviceBotAction {
    public data object None : DeviceBotAction

    public data class Bind(public val bot: String) : DeviceBotAction

    public data class Create(public val creationId: String) : DeviceBotAction
}

public data class DeviceBotDecision(
    public val action: DeviceBotAction,
    public val state: DeviceBotState,
)

/** §6: Names and descriptions never identify a Bot; only the binding and creation ID do. */
public object DeviceBotBinding {
    /**
     * Returns the action and the state to persist **before** acting.
     * Entries of unknown keys are never touched.
     */
    public fun decide(
        state: DeviceBotState,
        key: String,
        newCreationId: String,
        alias: String? = null,
    ): DeviceBotDecision {
        val nextBindings = LinkedHashMap(state.bindings)
        val nextIntents = LinkedHashMap(state.intents)
        val existingBound = nextBindings[key]
        if (existingBound != null && existingBound in state.roster) {
            return DeviceBotDecision(DeviceBotAction.None, state)
        }
        // A stale binding is dropped first.
        nextBindings.remove(key)
        if (alias != null) {
            val aliased = nextBindings[alias]
            if (aliased != null && aliased in state.roster) {
                nextBindings[key] = aliased
                return DeviceBotDecision(
                    action = DeviceBotAction.Bind(bot = aliased),
                    state = state.copy(bindings = nextBindings, intents = nextIntents),
                )
            }
        }
        val existingIntent = nextIntents[key]
        if (existingIntent != null) {
            val createdBot = state.created[existingIntent]
            if (createdBot != null && createdBot in state.roster) {
                nextBindings[key] = createdBot
                nextIntents.remove(key)
                return DeviceBotDecision(
                    action = DeviceBotAction.Bind(bot = createdBot),
                    state = state.copy(bindings = nextBindings, intents = nextIntents),
                )
            }
            return DeviceBotDecision(
                action = DeviceBotAction.Create(creationId = existingIntent),
                state = state.copy(bindings = nextBindings, intents = nextIntents),
            )
        }
        nextIntents[key] = newCreationId
        return DeviceBotDecision(
            action = DeviceBotAction.Create(creationId = newCreationId),
            state = state.copy(bindings = nextBindings, intents = nextIntents),
        )
    }

    /** After a successful create. */
    public fun complete(state: DeviceBotState, key: String, bot: String): DeviceBotState {
        val nextBindings = LinkedHashMap(state.bindings)
        val nextIntents = LinkedHashMap(state.intents)
        nextBindings[key] = bot
        nextIntents.remove(key)
        return state.copy(bindings = nextBindings, intents = nextIntents)
    }
}
