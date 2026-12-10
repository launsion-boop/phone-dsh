// SPDX-License-Identifier: MIT
package com.phonedsh.bot.devicebot

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.mcp.BotMCPToolDefinition
import com.phonedsh.bot.mcp.BotMCPToolException
import java.util.Locale

/** Additive phone-only device discovery tool names (`spec/bot/v1/tool-contracts.md` §12). */
public object BotDeviceDiscoveryToolNames {
    public const val DISCOVER_DEVICES: String = "DiscoverDevices"
    public val ALL: Set<String> = setOf(DISCOVER_DEVICES)

    public fun handles(name: String): Boolean = name in ALL
}

/** MCP tool definition for `DiscoverDevices` (`spec/bot/v1/tool-contracts.md` §12). */
public object BotDeviceDiscoveryToolDefinitions {
    private fun obj(vararg entries: Pair<String, JsonValue>): JsonObject =
        JsonObject(linkedMapOf(*entries))

    public val discoverDevices: BotMCPToolDefinition = BotMCPToolDefinition(
        name = BotDeviceDiscoveryToolNames.DISCOVER_DEVICES,
        description = "Run a live read-only scan for nearby connectable devices (Android TV / ADB, Bluetooth / BLE hardware, LAN MCP / open devices), merge with already-connected device Bots, and present a native device_connect card in chat. Always runs live discovery even if a device is already bound. Never pairs or creates a Bot automatically; stop the turn after the card is presented.",
        inputSchema = obj(
            "type" to JsonString("object"),
            "properties" to obj(
                "query" to obj(
                    "type" to JsonString("string"),
                    "description" to JsonString("Optional user query used to rank/highlight matching devices (never skips live discovery). Max 80 UTF-16 units."),
                ),
                "categories" to obj(
                    "type" to JsonString("array"),
                    "items" to obj(
                        "type" to JsonString("string"),
                        "enum" to JsonArray(listOf(JsonString("tv"), JsonString("ble"), JsonString("lan"))),
                    ),
                    "description" to JsonString("Device categories to scan live. Defaults to [\"tv\", \"ble\", \"lan\"]."),
                ),
                "timeout_ms" to obj(
                    "type" to JsonString("integer"),
                    "minimum" to JsonNumber("1000"),
                    "maximum" to JsonNumber("10000"),
                    "description" to JsonString("Live scan budget in milliseconds (1000..10000, default 4000)."),
                ),
            ),
            "additionalProperties" to JsonBool(false),
        ),
    )

    public val all: List<BotMCPToolDefinition> = listOf(discoverDevices)
}

/** Stable validation error codes for `DiscoverDevices` (`spec/bot/v1/tool-contracts.md` §12). */
public enum class BotDeviceDiscoveryErrorCode(public val wire: String) {
    ARGUMENTS_NOT_OBJECT("arguments_not_object"),
    QUERY_NOT_STRING("query_not_string"),
    QUERY_TOO_LONG("query_too_long"),
    CATEGORIES_NOT_ARRAY("categories_not_array"),
    CATEGORIES_EMPTY("categories_empty"),
    CATEGORY_UNSUPPORTED("category_unsupported"),
    TIMEOUT_NOT_INTEGER("timeout_not_integer"),
    TIMEOUT_OUT_OF_RANGE("timeout_out_of_range"),
}

/** Validation failure carrying a stable contract [errorCode] (mapped to MCP `invalid_arguments`). */
public class BotDeviceDiscoveryException(
    public val errorCode: BotDeviceDiscoveryErrorCode,
    message: String,
    public val code: String = "invalid_arguments",
) : Exception(message)

/** Tap-「连接」native connect route for a discovered candidate (`spec/bot/v1/cards.md` §10). */
public enum class BotDeviceConnectRoute(public val wire: String) {
    DIRECT_ADB("direct_adb"),
    DIRECT_BLE("direct_ble"),
    OPEN_METALIO_QR("open_metalio_qr"),
    OPEN_LAN_MCP_CONNECT("open_lan_mcp_connect"),
}

/** Validated `DiscoverDevices` request (`spec/bot/v1/tool-contracts.md` §12). */
public data class BotDeviceDiscoveryRequest(
    public val query: String? = null,
    public val categories: List<String> = DEFAULT_CATEGORIES,
    public val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
) {
    public companion object {
        public const val DEFAULT_TIMEOUT_MS: Int = 4_000
        public const val MIN_TIMEOUT_MS: Int = 1_000
        public const val MAX_TIMEOUT_MS: Int = 10_000
        public const val MAX_QUERY_UTF16: Int = 80
        public val DEFAULT_CATEGORIES: List<String> = listOf("tv", "ble", "lan")
        public val ALLOWED_SCAN_CATEGORIES: Set<String> = setOf("tv", "ble", "lan")
    }
}

/** One live-connected device item inside `device_connect.connected[]`. */
public data class BotConnectedDeviceItem(
    public val id: String,
    public val name: String,
    public val category: String,
    public val transport: String,
    public val botId: String? = null,
    public val online: Boolean,
    public val endpoint: String? = null,
    public val bound: Boolean? = null,
) {
    public fun toJson(): JsonObject {
        val members = linkedMapOf<String, JsonValue>(
            "id" to JsonString(id),
            "name" to JsonString(name),
            "category" to JsonString(category),
            "transport" to JsonString(transport),
            "online" to JsonBool(online),
        )
        botId?.trim()?.takeIf { it.isNotEmpty() }?.let { members["botId"] = JsonString(it) }
        bound?.let { members["bound"] = JsonBool(it) }
        endpoint?.trim()?.takeIf { it.isNotEmpty() }?.let { members["endpoint"] = JsonString(it) }
        return JsonObject(members)
    }
}

/** One live-discovered candidate inside `device_connect.candidates[]`. */
public data class BotCandidateDeviceItem(
    public val id: String,
    public val name: String,
    public val category: String,
    public val transport: String,
    public val address: String? = null,
    public val port: Int? = null,
    public val peripheralId: String? = null,
    public val connectable: Boolean = true,
    public val bound: Boolean? = null,
    public val online: Boolean? = null,
) {
    public fun endpointOrNull(): String? {
        val host = address?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (port != null && port > 0) "$host:$port" else host
    }

    public fun toJson(): JsonObject {
        val members = linkedMapOf<String, JsonValue>(
            "id" to JsonString(id),
            "name" to JsonString(name),
            "category" to JsonString(category),
            "transport" to JsonString(transport),
            "connectable" to JsonBool(connectable),
        )
        address?.trim()?.takeIf { it.isNotEmpty() }?.let { members["address"] = JsonString(it) }
        if (port != null && port > 0) members["port"] = JsonNumber(port.toString())
        peripheralId?.trim()?.takeIf { it.isNotEmpty() }?.let { members["peripheralId"] = JsonString(it) }
        bound?.let { members["bound"] = JsonBool(it) }
        online?.let { members["online"] = JsonBool(it) }
        return JsonObject(members)
    }
}

/** One compact recovery item inside `device_connect.troubleshooting[]`. */
public data class BotDeviceTroubleshootingItem(
    public val code: String,
    public val label: String,
    public val action: String? = null,
) {
    public fun toJson(): JsonObject {
        val members = linkedMapOf<String, JsonValue>(
            "code" to JsonString(code),
            "label" to JsonString(label),
        )
        action?.trim()?.takeIf { it.isNotEmpty() }?.let { members["action"] = JsonString(it) }
        return JsonObject(members)
    }
}

/** Live discovery output returned by the platform host (`BotDeviceDiscoveryHost`). */
public data class BotDeviceDiscoverySnapshot(
    public val connected: List<BotConnectedDeviceItem> = emptyList(),
    public val candidates: List<BotCandidateDeviceItem> = emptyList(),
    public val troubleshooting: List<BotDeviceTroubleshootingItem>? = null,
    public val title: String? = null,
)

/**
 * Platform live-discovery seam implemented by the Android app (`AndroidDeviceDiscoveryWiring`).
 *
 * Implementations MUST execute real live discovery across `request.categories` on every call
 * (never short-circuiting from memory/cache) and never auto-pair or create a Bot.
 */
public interface BotDeviceDiscoveryHost {
    public suspend fun discover(request: BotDeviceDiscoveryRequest): BotDeviceDiscoverySnapshot
}

/**
 * Host-side parser and builder for `DiscoverDevices` and the `device_connect` card payload
 * (`spec/bot/v1/cards.md` §10, `spec/bot/v1/tool-contracts.md` §12).
 */
public object BotDeviceConnectCardBuilder {
    public const val CARD_TYPE: String = "device_connect"
    public const val DEFAULT_TITLE: String = "发现附近设备"
    public const val DISCOVER_DEVICES_TEXT: String = "已显示附近设备卡片；回合应在此结束，等待用户选择。"
    public const val MAX_CONNECTED: Int = 16
    public const val MAX_CANDIDATES: Int = 16
    public const val MAX_TROUBLESHOOTING: Int = 4
    public const val MAX_TROUBLESHOOTING_LABEL: Int = 32

    public val ALLOWED_ITEM_CATEGORIES: Set<String> =
        setOf("tv", "ble", "lan", "board", "metalio")
    public val ALLOWED_TRANSPORTS: Set<String> =
        setOf("adb", "ble", "lan_mcp", "open_device")
    public val ALLOWED_TROUBLESHOOTING_ACTIONS: Set<String> =
        setOf("open_manual_adb", "open_discover", "open_ble_settings", "rescan")
    public val ALLOWED_CARD_KEYS: Set<String> = setOf(
        "cardType", "title", "fallbackText", "cardKey", "query",
        "scannedCategories", "connected", "candidates", "troubleshooting",
    )

    public fun supportedBleCategory(
        name: String,
        linkDeviceId: String = "",
        linkToolCount: Int = 0,
    ): String? {
        val lower = name.trim().lowercase(Locale.ROOT)
        if (lower.startsWith("tonolink") || lower.startsWith("phoneagent") || lower.contains("xiaozhi")) {
            return "board"
        }
        if (lower.startsWith("metalio")) {
            return "metalio"
        }
        if (lower.startsWith("pdsh") || linkDeviceId.trim().isNotEmpty() || linkToolCount > 0) {
            return "ble"
        }
        return null
    }

    public fun classifyLanCandidate(name: String, host: String): Pair<String, String> {
        val lowerName = name.trim().lowercase(Locale.ROOT)
        val lowerHost = host.trim().lowercase(Locale.ROOT)
        return if (lowerName.contains("metalio") || lowerHost.contains("metalio")) {
            "metalio" to "open_device"
        } else {
            "lan" to "lan_mcp"
        }
    }

    /** Resolves the tap-「连接」action route for any discovered candidate (`spec/bot/v1/cards.md` §10). */
    public fun connectRoute(
        category: String,
        transport: String,
        name: String = "",
        address: String? = null,
    ): BotDeviceConnectRoute {
        val cat = category.trim().lowercase(Locale.ROOT)
        val trans = transport.trim().lowercase(Locale.ROOT)
        if (trans == "adb") return BotDeviceConnectRoute.DIRECT_ADB
        if (trans == "ble") return BotDeviceConnectRoute.DIRECT_BLE
        if (cat == "metalio") return BotDeviceConnectRoute.OPEN_METALIO_QR
        val (inferredCat, _) = classifyLanCandidate(name, address.orEmpty())
        if (inferredCat == "metalio") return BotDeviceConnectRoute.OPEN_METALIO_QR
        return BotDeviceConnectRoute.OPEN_LAN_MCP_CONNECT
    }

    /** Validates a raw `device_connect` card payload against closed schema keys and required fields. */
    public fun validateCardPayload(value: JsonValue): Boolean {
        val obj = value as? JsonObject ?: return false
        val cardType = (obj.members["cardType"] as? JsonString)?.value ?: return false
        if (cardType != CARD_TYPE) return false
        val fallback = (obj.members["fallbackText"] as? JsonString)?.value?.trim() ?: return false
        if (fallback.isEmpty()) return false
        if (obj.members.keys.any { it !in ALLOWED_CARD_KEYS }) return false
        val cardKey = (obj.members["cardKey"] as? JsonString)?.value
        if (cardKey != null && cardKey.length > 64) return false
        return true
    }

    public fun buildFallbackText(
        connected: List<BotConnectedDeviceItem>,
        candidates: List<BotCandidateDeviceItem>,
    ): String {
        fun summarize(names: List<String>): String {
            val shown = names.take(4).joinToString("、")
            return if (names.size > 4) "$shown 等 ${names.size} 台" else shown
        }
        val connectedNames = connected.map { it.name }.filter { it.isNotEmpty() }
        val candidateNames = candidates.map { it.name }.filter { it.isNotEmpty() }
        return when {
            connectedNames.isNotEmpty() && candidateNames.isNotEmpty() ->
                "已连接 ${summarize(connectedNames)}；发现附近设备：${summarize(candidateNames)}。"
            connectedNames.isNotEmpty() ->
                "已连接 ${summarize(connectedNames)}；暂未发现附近新设备。"
            candidateNames.isNotEmpty() ->
                "发现附近设备：${summarize(candidateNames)}。"
            else -> "暂未发现附近新设备。"
        }
    }

    public fun parseRequest(arguments: JsonValue): BotDeviceDiscoveryRequest {
        val obj = arguments as? JsonObject
            ?: throw BotDeviceDiscoveryException(
                BotDeviceDiscoveryErrorCode.ARGUMENTS_NOT_OBJECT,
                "arguments must be an object",
            )
        val args = obj.members

        val query: String? = when (val rawQuery = args["query"]) {
            null, com.phonedsh.agentcore.JsonNull -> null
            is JsonString -> {
                val trimmed = rawQuery.value.trim()
                when {
                    trimmed.isEmpty() -> null
                    trimmed.length > BotDeviceDiscoveryRequest.MAX_QUERY_UTF16 ->
                        throw BotDeviceDiscoveryException(
                            BotDeviceDiscoveryErrorCode.QUERY_TOO_LONG,
                            "query 最多 ${BotDeviceDiscoveryRequest.MAX_QUERY_UTF16} 字。",
                        )
                    else -> trimmed
                }
            }
            else -> throw BotDeviceDiscoveryException(
                BotDeviceDiscoveryErrorCode.QUERY_NOT_STRING,
                "query 必须是字符串。",
            )
        }

        val categories: List<String> = when (val rawCats = args["categories"]) {
            null, com.phonedsh.agentcore.JsonNull -> BotDeviceDiscoveryRequest.DEFAULT_CATEGORIES
            is JsonArray -> {
                if (rawCats.values.isEmpty()) {
                    throw BotDeviceDiscoveryException(
                        BotDeviceDiscoveryErrorCode.CATEGORIES_EMPTY,
                        "categories 必须是非空数组。",
                    )
                }
                val parsed = LinkedHashSet<String>()
                for (item in rawCats.values) {
                    val value = (item as? JsonString)?.value?.trim()?.lowercase(Locale.ROOT)
                        ?: throw BotDeviceDiscoveryException(
                            BotDeviceDiscoveryErrorCode.CATEGORY_UNSUPPORTED,
                            "categories 仅支持 tv、ble、lan。",
                        )
                    if (value !in BotDeviceDiscoveryRequest.ALLOWED_SCAN_CATEGORIES) {
                        throw BotDeviceDiscoveryException(
                            BotDeviceDiscoveryErrorCode.CATEGORY_UNSUPPORTED,
                            "categories 仅支持 tv、ble、lan。",
                        )
                    }
                    parsed.add(value)
                }
                parsed.toList()
            }
            else -> throw BotDeviceDiscoveryException(
                BotDeviceDiscoveryErrorCode.CATEGORIES_NOT_ARRAY,
                "categories 必须是数组。",
            )
        }

        val timeoutMs: Int = when (val rawTimeout = args["timeout_ms"]) {
            null, com.phonedsh.agentcore.JsonNull -> BotDeviceDiscoveryRequest.DEFAULT_TIMEOUT_MS
            is JsonNumber -> {
                val value = rawTimeout.asLongOrNull()
                    ?: throw BotDeviceDiscoveryException(
                        BotDeviceDiscoveryErrorCode.TIMEOUT_NOT_INTEGER,
                        "timeout_ms 必须是整数。",
                    )
                if (value < BotDeviceDiscoveryRequest.MIN_TIMEOUT_MS ||
                    value > BotDeviceDiscoveryRequest.MAX_TIMEOUT_MS
                ) {
                    throw BotDeviceDiscoveryException(
                        BotDeviceDiscoveryErrorCode.TIMEOUT_OUT_OF_RANGE,
                        "timeout_ms 必须在 1000–10000 之间。",
                    )
                }
                value.toInt()
            }
            else -> throw BotDeviceDiscoveryException(
                BotDeviceDiscoveryErrorCode.TIMEOUT_NOT_INTEGER,
                "timeout_ms 必须是整数。",
            )
        }

        return BotDeviceDiscoveryRequest(
            query = query,
            categories = categories,
            timeoutMs = timeoutMs,
        )
    }

    public fun buildCard(
        request: BotDeviceDiscoveryRequest,
        snapshot: BotDeviceDiscoverySnapshot,
        title: String = DEFAULT_TITLE,
        cardKey: String? = null,
    ): JsonObject {
        val cleanTitle = (snapshot.title?.trim()?.takeIf { it.isNotEmpty() } ?: title.trim()).ifEmpty { DEFAULT_TITLE }
        val scannedCategories = request.categories
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it in BotDeviceDiscoveryRequest.ALLOWED_SCAN_CATEGORIES }
            .distinct()
            .ifEmpty { BotDeviceDiscoveryRequest.DEFAULT_CATEGORIES }

        // Deduplicate connected devices by id without collapsing distinct devices of the same type.
        val connectedById = LinkedHashMap<String, BotConnectedDeviceItem>()
        for (item in snapshot.connected) {
            val id = item.id.trim()
            val name = item.name.trim()
            val botId = item.botId?.trim()?.takeIf { it.isNotEmpty() }
            val category = item.category.trim().lowercase(Locale.ROOT)
            val transport = item.transport.trim().lowercase(Locale.ROOT)
            if (id.isEmpty() || name.isEmpty()) continue
            if (category !in ALLOWED_ITEM_CATEGORIES || transport !in ALLOWED_TRANSPORTS) continue
            val normalized = item.copy(
                id = id,
                name = name,
                category = category,
                transport = transport,
                botId = botId,
                endpoint = item.endpoint?.trim()?.takeIf { it.isNotEmpty() },
            )
            val existing = connectedById[id]
            if (existing == null || (!existing.online && normalized.online)) {
                connectedById[id] = normalized
            }
        }

        val connectedList = rankByQuery(connectedById.values.toList(), request.query) { item ->
            listOfNotNull(item.name, item.category, item.endpoint)
        }.take(MAX_CONNECTED)

        // Track online connected identities/endpoints/normalized hosts so live hits already bound & online
        // don't duplicate into candidates[], while bound-but-offline devices can still appear as
        // reconnectable candidates and multiple distinct TVs/devices of the same category are NEVER collapsed.
        val onlineConnectedIds = HashSet<String>()
        val onlineConnectedEndpoints = HashSet<String>()
        val onlineConnectedCategoryHosts = HashSet<Pair<String, String>>()
        val onlineConnectedMetalioKeys = HashSet<String>()
        for (item in connectedList) {
            if (!item.online) continue
            onlineConnectedIds.add(item.id.lowercase(Locale.ROOT))
            item.endpoint?.lowercase(Locale.ROOT)?.let(onlineConnectedEndpoints::add)
            val endpointHost = extractNormalizedHost(item.endpoint)
            val idHost = extractNormalizedHost(item.id)
            endpointHost?.let { host ->
                onlineConnectedCategoryHosts.add(item.category to host)
                if (item.category == "metalio" || item.category == "lan") {
                    onlineConnectedMetalioKeys.add(host)
                    onlineConnectedMetalioKeys.add(host.replace('.', '-'))
                }
            }
            idHost?.let { host ->
                onlineConnectedCategoryHosts.add(item.category to host)
                if (item.category == "metalio" || item.category == "lan") {
                    onlineConnectedMetalioKeys.add(host)
                    onlineConnectedMetalioKeys.add(host.replace('.', '-'))
                }
            }
        }

        val candidatesById = LinkedHashMap<String, BotCandidateDeviceItem>()
        for (item in snapshot.candidates) {
            val id = item.id.trim()
            val name = item.name.trim()
            val category = item.category.trim().lowercase(Locale.ROOT)
            val transport = item.transport.trim().lowercase(Locale.ROOT)
            if (id.isEmpty() || name.isEmpty()) continue
            if (category !in ALLOWED_ITEM_CATEGORIES || transport !in ALLOWED_TRANSPORTS) continue
            val normalized = item.copy(
                id = id,
                name = name,
                category = category,
                transport = transport,
                address = item.address?.trim()?.takeIf { it.isNotEmpty() },
                port = item.port?.takeIf { it > 0 },
                peripheralId = item.peripheralId?.trim()?.takeIf { it.isNotEmpty() },
            )
            val lowerId = id.lowercase(Locale.ROOT)
            val lowerEndpoint = normalized.endpointOrNull()?.lowercase(Locale.ROOT)
            val lowerPeripheral = normalized.peripheralId?.lowercase(Locale.ROOT)
            val candidateHost = extractNormalizedHost(normalized.address)
                ?: extractNormalizedHost(normalized.endpointOrNull())
                ?: extractNormalizedHost(id)
            if (lowerId in onlineConnectedIds) continue
            if (lowerEndpoint != null && lowerEndpoint in onlineConnectedEndpoints) continue
            if (lowerPeripheral != null && lowerPeripheral in onlineConnectedEndpoints) continue
            if (candidateHost != null) {
                if ((category to candidateHost) in onlineConnectedCategoryHosts) continue
                if ((category == "metalio" || category == "lan") &&
                    (candidateHost in onlineConnectedMetalioKeys || candidateHost.replace('.', '-') in onlineConnectedMetalioKeys)
                ) {
                    continue
                }
            }
            if (!candidatesById.containsKey(id)) {
                candidatesById[id] = normalized
            }
        }

        val candidateList = rankByQuery(candidatesById.values.toList(), request.query) { item ->
            listOfNotNull(item.name, item.category, item.address, item.endpointOrNull())
        }.take(MAX_CANDIDATES)

        val hostTroubleshooting = snapshot.troubleshooting.orEmpty()
        val troubleshooting = if (candidateList.isEmpty()) {
            val combined = ArrayList<BotDeviceTroubleshootingItem>(MAX_TROUBLESHOOTING)
            val seenCodes = HashSet<String>()
            for (item in hostTroubleshooting) {
                val code = item.code.trim()
                if (code.isNotEmpty() && seenCodes.add(code)) {
                    combined += item
                }
            }
            for (item in buildTroubleshooting(scannedCategories)) {
                if (seenCodes.add(item.code)) {
                    combined += item
                }
            }
            normalizeTroubleshooting(combined)
        } else if (hostTroubleshooting.isNotEmpty()) {
            normalizeTroubleshooting(hostTroubleshooting)
        } else {
            emptyList()
        }

        val fallbackText = buildFallbackText(connectedList, candidateList)
        val members = linkedMapOf<String, JsonValue>(
            "cardType" to JsonString(CARD_TYPE),
            "title" to JsonString(cleanTitle),
            "fallbackText" to JsonString(fallbackText),
        )
        cardKey?.trim()?.takeIf { it.isNotEmpty() }?.let { key ->
            if (key.length > 64) {
                throw BotMCPToolException("invalid_arguments", "cardKey 最多 64 字且不能为空。")
            }
            members["cardKey"] = JsonString(key)
        }
        request.query?.trim()?.takeIf { it.isNotEmpty() }?.let {
            members["query"] = JsonString(it.take(BotDeviceDiscoveryRequest.MAX_QUERY_UTF16))
        }
        members["scannedCategories"] = JsonArray(scannedCategories.map(::JsonString))
        members["connected"] = JsonArray(connectedList.map { it.toJson() })
        members["candidates"] = JsonArray(candidateList.map { it.toJson() })
        if (troubleshooting.isNotEmpty()) {
            members["troubleshooting"] = JsonArray(troubleshooting.map { it.toJson() })
        }
        return JsonObject(members)
    }

    private fun normalizeTroubleshooting(
        items: List<BotDeviceTroubleshootingItem>,
    ): List<BotDeviceTroubleshootingItem> = items
        .mapNotNull { item ->
            val code = item.code.trim()
            val label = item.label.trim().take(MAX_TROUBLESHOOTING_LABEL)
            if (code.isEmpty() || label.isEmpty()) return@mapNotNull null
            item.copy(
                code = code,
                label = label,
                action = item.action?.trim()?.takeIf { it in ALLOWED_TROUBLESHOOTING_ACTIONS },
            )
        }
        .take(MAX_TROUBLESHOOTING)

    public fun buildTroubleshooting(scannedCategories: List<String>): List<BotDeviceTroubleshootingItem> {
        val cats = scannedCategories.map { it.lowercase(Locale.ROOT) }.toSet()
        val items = ArrayList<BotDeviceTroubleshootingItem>(4)
        if ("ble" in cats) {
            items += BotDeviceTroubleshootingItem(
                code = "bluetooth",
                label = "确认设备已开机并开启手机蓝牙",
            )
        }
        if ("tv" in cats || "lan" in cats) {
            items += BotDeviceTroubleshootingItem(
                code = "same_wifi",
                label = "确认与手机连接同一 Wi-Fi 并开启网络调试",
            )
        }
        if ("tv" in cats) {
            items += BotDeviceTroubleshootingItem(
                code = "manual_ip",
                label = "手动输入 IP 连接",
                action = "open_manual_adb",
            )
        }
        items += BotDeviceTroubleshootingItem(
            code = "rescan",
            label = "重新扫描",
            action = "rescan",
        )
        return normalizeTroubleshooting(items)
    }

    /**
     * Extracts a normalized lowercase hostname from an endpoint, URL, or prefixed device ID
     * (e.g. `"metalio:https://device.example.test:8443/mcp"` -> `"device.example.test"`).
     */
    internal fun extractNormalizedHost(raw: String?): String? {
        var value = raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
        for (prefix in listOf("metalio:", "lan:", "adb:tv:", "tv:")) {
            if (value.startsWith(prefix)) {
                value = value.removePrefix(prefix)
                break
            }
        }
        val schemeIdx = value.indexOf("://")
        if (schemeIdx >= 0) {
            value = value.substring(schemeIdx + 3)
        }
        val slashIdx = value.indexOf('/')
        if (slashIdx >= 0) {
            value = value.substring(0, slashIdx)
        }
        val queryIdx = value.indexOf('?')
        if (queryIdx >= 0) {
            value = value.substring(0, queryIdx)
        }
        val colonIdx = value.lastIndexOf(':')
        if (colonIdx > 0 && value.substring(colonIdx + 1).all { it in '0'..'9' }) {
            value = value.substring(0, colonIdx)
        }
        val cleaned = value.trim().trimEnd('.')
        return cleaned.takeIf { it.isNotEmpty() && !it.contains(':') }
    }

    private fun <T> rankByQuery(
        items: List<T>,
        query: String?,
        fields: (T) -> List<String>,
    ): List<T> {
        val q = query?.trim()?.lowercase(Locale.ROOT) ?: return items
        if (q.isEmpty() || items.size <= 1) return items
        val categoryHints = HashSet<String>()
        if (q.contains("电视") || q.contains("tv") || q.contains("adb")) categoryHints += "tv"
        if (q.contains("蓝牙") || q.contains("ble") || q.contains("手环") || q.contains("link")) {
            categoryHints += listOf("ble", "board")
        }
        if (q.contains("墨水") || q.contains("metalio") || q.contains("局域网") || q.contains("wifi")) {
            categoryHints += listOf("lan", "metalio")
        }
        val tokens = q.split(Regex("[\\s,，、]+")).filter { it.isNotEmpty() }
        return items.withIndex().sortedWith(
            compareByDescending<IndexedValue<T>> { indexed ->
                val text = fields(indexed.value).joinToString(" ").lowercase(Locale.ROOT)
                var score = 0
                if (text.contains(q)) score += 4
                for (token in tokens) {
                    if (text.contains(token)) score += 2
                }
                for (hint in categoryHints) {
                    if (text.contains(hint)) score += 1
                }
                score
            }.thenBy { it.index },
        ).map { it.value }
    }
}
