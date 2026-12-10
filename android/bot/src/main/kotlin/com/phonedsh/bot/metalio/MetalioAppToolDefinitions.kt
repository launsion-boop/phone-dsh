// SPDX-License-Identifier: MIT
package com.phonedsh.bot.metalio

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.authz.BotToolEffect
import com.phonedsh.bot.authz.BotToolMutability
import com.phonedsh.bot.authz.BotToolPolicy
import com.phonedsh.bot.mcp.BotMCPToolDefinition
import java.util.Locale

/**
 * Tool definitions of `metalio-elf-app-v1`. Names, descriptions and input schemas are frozen in
 * the `metalioElfApp` section of `spec/bot/v1/golden/tool-catalog.phone.json`.
 */
public object MetalioAppToolDefinitions {
    private fun obj(vararg entries: Pair<String, JsonValue>): JsonObject =
        JsonObject(linkedMapOf(*entries))

    public val connect: BotMCPToolDefinition = BotMCPToolDefinition(
        name = MetalioAppToolNames.CONNECT,
        description = "Connect this phone to a Metalio E-Ink 4 Plus over stock v2.0.89+ Wi-Fi/hotspot file transfer or reconnect an already-enrolled session. Pass host (private LAN IPv4 such as 192.168.1.50 or http://192.168.4.1/); omit host to reconnect the enrolled session, falling back to the stock hotspot 192.168.4.1 only when no session is enrolled. Returns SD card storage and installed ELF apps.",
        inputSchema = obj(
            "type" to JsonString("object"),
            "properties" to obj(
                "host" to obj("type" to JsonString("string"), "minLength" to JsonNumber("1")),
            ),
            "additionalProperties" to JsonBool(false),
        ),
    )

    public val build: BotMCPToolDefinition = BotMCPToolDefinition(
        name = MetalioAppToolNames.BUILD,
        description = "Compile and link a freestanding C ELF app (int app_main(int argc, char** argv) against app_api.h ABI 1) for Metalio E-Ink 4 Plus (ESP32-S31, RISC-V ilp32f) locally on this phone in a few seconds. Pass source (complete C source) or omit source to build the starter demo app. Validates imported symbols against app_runtime_math.def and embeds a 128x128 XZIC icon. Returns elfSha256 and bytes for MetalioAppInstall.",
        inputSchema = obj(
            "type" to JsonString("object"),
            "properties" to obj(
                "source" to obj(
                    "type" to JsonString("string"),
                    "minLength" to JsonNumber("1"),
                    "maxLength" to JsonNumber(MetalioAppBinding.MAX_SOURCE_BYTES.toString()),
                ),
                "iconPbm" to obj(
                    "type" to JsonString("string"),
                    "minLength" to JsonNumber("1"),
                    "maxLength" to JsonNumber(MetalioAppBinding.MAX_ICON_PBM_BYTES.toString()),
                ),
            ),
            "additionalProperties" to JsonBool(false),
        ),
    )

    public val list: BotMCPToolDefinition = BotMCPToolDefinition(
        name = MetalioAppToolNames.LIST,
        description = "List ELF apps currently installed in /metalio/e-ink/apps on the connected Metalio E-Ink 4 Plus along with SD card free/total storage.",
        inputSchema = obj(
            "type" to JsonString("object"),
            "properties" to obj(),
            "additionalProperties" to JsonBool(false),
        ),
    )

    public val install: BotMCPToolDefinition = BotMCPToolDefinition(
        name = MetalioAppToolNames.INSTALL,
        description = "Wirelessly install an ELF app compiled earlier in this app session onto the connected Metalio E-Ink 4 Plus (stock v2.0.89+) over Wi-Fi / AP file transfer into /metalio/e-ink/apps/<name>/. Pass elfSha256 from MetalioAppBuild, appId (lowercase slug), and name (1-40 chars). Always asks the user to confirm on the phone first.",
        inputSchema = obj(
            "type" to JsonString("object"),
            "required" to JsonArray(listOf(JsonString("elfSha256"), JsonString("appId"), JsonString("name"))),
            "properties" to obj(
                "elfSha256" to obj("type" to JsonString("string"), "pattern" to JsonString("^[0-9a-f]{64}$")),
                "appId" to obj("type" to JsonString("string"), "pattern" to JsonString("^[a-z][a-z0-9_-]{0,47}$")),
                "name" to obj(
                    "type" to JsonString("string"),
                    "minLength" to JsonNumber("1"),
                    "maxLength" to JsonNumber(MetalioAppBinding.MAX_APP_NAME_LENGTH.toString()),
                ),
                "nameEn" to obj("type" to JsonString("string"), "minLength" to JsonNumber("1"), "maxLength" to JsonNumber("64")),
                "version" to obj("type" to JsonString("string"), "pattern" to JsonString("^[0-9]+\\.[0-9]+\\.[0-9]+$")),
                "description" to obj("type" to JsonString("string"), "minLength" to JsonNumber("1"), "maxLength" to JsonNumber("240")),
            ),
            "additionalProperties" to JsonBool(false),
        ),
    )

    public val remove: BotMCPToolDefinition = BotMCPToolDefinition(
        name = MetalioAppToolNames.REMOVE,
        description = "Delete an installed ELF app directory from /metalio/e-ink/apps/<name> on the connected Metalio E-Ink 4 Plus over Wi-Fi / AP file transfer. Pass name from MetalioAppList. Always asks the user to confirm on the phone first.",
        inputSchema = obj(
            "type" to JsonString("object"),
            "required" to JsonArray(listOf(JsonString("name"))),
            "properties" to obj(
                "name" to obj(
                    "type" to JsonString("string"),
                    "minLength" to JsonNumber("1"),
                    "maxLength" to JsonNumber(MetalioAppBinding.MAX_INSTALLED_NAME_LENGTH.toString()),
                ),
            ),
            "additionalProperties" to JsonBool(false),
        ),
    )

    public val all: List<BotMCPToolDefinition> = listOf(connect, build, list, install, remove)
}

/** Effect classifications frozen in `spec/bot/v1/golden/tool-effects.phone.json`. */
public object MetalioAppToolEffects {
    public const val CONNECT_OPERATION: String = "device.metalio.connect"
    public const val BUILD_OPERATION: String = "device.metalio.build"
    public const val LIST_OPERATION: String = "device.metalio.list"
    public const val INSTALL_OPERATION: String = "device.metalio.install"
    public const val REMOVE_OPERATION: String = "device.metalio.remove"

    public fun connectEffect(host: String, isMcp: Boolean = false): BotToolEffect {
        val normalized = MetalioAppBinding.normalizeTransferHost(host).orEmpty()
        val resource = if (normalized.isNotEmpty()) "metalio:connect&host=$normalized" else "metalio:connect"
        return BotToolEffect(
            tool = MetalioAppToolNames.CONNECT,
            operation = CONNECT_OPERATION,
            resource = resource,
            target = resource,
            mutability = BotToolMutability.WRITE,
            policy = BotToolPolicy.AUTO,
            label = "连接 Metalio 墨水屏",
            detail = "通过局域网 Wi-Fi 或设备热点连接 Metalio E-Ink 4 Plus 网页传输服务。",
            known = true,
            isMcp = isMcp,
        )
    }

    public fun buildEffect(isMcp: Boolean = false): BotToolEffect = BotToolEffect(
        tool = MetalioAppToolNames.BUILD,
        operation = BUILD_OPERATION,
        resource = "metalio:build",
        target = "metalio:build",
        mutability = BotToolMutability.READ,
        policy = BotToolPolicy.AUTO,
        label = "编译 Metalio 墨水屏应用",
        detail = "在手机本地离线编译 ESP32-S31 RISC-V ilp32f ELF 应用，不向设备发送任何内容。",
        known = true,
        isMcp = isMcp,
    )

    public fun listEffect(isMcp: Boolean = false): BotToolEffect = BotToolEffect(
        tool = MetalioAppToolNames.LIST,
        operation = LIST_OPERATION,
        resource = "metalio:list",
        target = "metalio:list",
        mutability = BotToolMutability.READ,
        policy = BotToolPolicy.AUTO,
        label = "查看 Metalio 已装应用",
        detail = "只读取 Metalio 墨水屏 SD 卡空间与 /metalio/e-ink/apps 中的已安装应用。",
        known = true,
        isMcp = isMcp,
    )

    public fun classifierInstallEffect(elfSha256: String, isMcp: Boolean = false): BotToolEffect {
        val digest = elfSha256.lowercase(Locale.ROOT)
        val resource = if (MetalioAppBinding.isValidSha256(digest)) "metalio:install&elf=$digest" else "metalio:install"
        return BotToolEffect(
            tool = MetalioAppToolNames.INSTALL,
            operation = INSTALL_OPERATION,
            resource = resource,
            target = resource,
            mutability = BotToolMutability.DESTRUCTIVE,
            policy = BotToolPolicy.ASK,
            label = "无线安装应用到 Metalio 墨水屏",
            detail = "通过 Wi-Fi / 热点网页传输将本次编译的 ELF 应用写入 Metalio SD 卡；每次安装都需要你确认。",
            known = true,
            isMcp = isMcp,
        )
    }

    public fun classifierRemoveEffect(name: String, isMcp: Boolean = false): BotToolEffect {
        val trimmed = name.trim()
        val resource = if (trimmed.isNotEmpty()) "metalio:remove&name=$trimmed" else "metalio:remove"
        return BotToolEffect(
            tool = MetalioAppToolNames.REMOVE,
            operation = REMOVE_OPERATION,
            resource = resource,
            target = resource,
            mutability = BotToolMutability.DESTRUCTIVE,
            policy = BotToolPolicy.ASK,
            label = "删除 Metalio 墨水屏应用",
            detail = "通过 Wi-Fi / 热点网页传输删除 Metalio SD 卡上的指定应用目录；删除后无法恢复，每次删除都需要你确认。",
            known = true,
            isMcp = isMcp,
        )
    }

    public fun installApprovalEffect(
        host: String,
        name: String,
        appId: String,
        bytes: Int,
        elfSha256: String,
    ): BotToolEffect {
        val resource = "metalio:install&elf=$elfSha256"
        val shortDigest = elfSha256.take(12)
        val kb = maxOf(1, (bytes + 1023) / 1024)
        return BotToolEffect(
            tool = MetalioAppToolNames.INSTALL,
            operation = INSTALL_OPERATION,
            resource = resource,
            target = resource,
            mutability = BotToolMutability.DESTRUCTIVE,
            policy = BotToolPolicy.ASK,
            label = "无线安装应用到 Metalio 墨水屏",
            detail = "即将把应用「$name」（$appId，${kb} KB，ELF 摘要 $shortDigest）通过 Wi-Fi 安装到 Metalio 墨水屏（$host）的 SD 卡。每次安装都需要你确认。",
            known = true,
            isMcp = false,
        )
    }

    public fun removeApprovalEffect(host: String, name: String): BotToolEffect {
        val resource = "metalio:remove&name=$name"
        return BotToolEffect(
            tool = MetalioAppToolNames.REMOVE,
            operation = REMOVE_OPERATION,
            resource = resource,
            target = resource,
            mutability = BotToolMutability.DESTRUCTIVE,
            policy = BotToolPolicy.ASK,
            label = "删除 Metalio 墨水屏应用",
            detail = "即将从 Metalio 墨水屏（$host）SD 卡删除应用「$name」（/metalio/e-ink/apps/$name）。删除后无法恢复。",
            known = true,
            isMcp = false,
        )
    }
}
