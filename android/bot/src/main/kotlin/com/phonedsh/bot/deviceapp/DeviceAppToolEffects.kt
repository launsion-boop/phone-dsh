// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.bot.authz.BotToolEffect
import com.phonedsh.bot.authz.BotToolMutability
import com.phonedsh.bot.authz.BotToolPolicy
import com.phonedsh.bot.mcp.BotMCPToolDefinition

/** Tool definitions for the four device-app host tools (bound Bots only). */
public object DeviceAppToolDefinitions {
    public val stage: BotMCPToolDefinition = BotMCPToolDefinition(
        name = DeviceAppToolNames.STAGE,
        description = "Check a device app bundle without installing it. Pass files:[{path,content}] (main.py and app.json are required). Runs the static check, hashes every file and returns the file list with sizes, the bundle digest, or the first violation (code, path, line). Read-only; nothing is sent to the device. The device is the one this Bot is bound to.",
        inputSchema = JsonObject(
            linkedMapOf(
                "type" to JsonString("object"),
                "required" to JsonArray(listOf(JsonString("files"))),
                "properties" to JsonObject(
                    linkedMapOf(
                        "files" to JsonObject(
                            linkedMapOf(
                                "type" to JsonString("array"),
                                "minItems" to JsonNumber("1"),
                                "maxItems" to JsonNumber("8"),
                                "items" to JsonObject(
                                    linkedMapOf(
                                        "type" to JsonString("object"),
                                        "required" to JsonArray(listOf(JsonString("path"), JsonString("content"))),
                                        "properties" to JsonObject(
                                            linkedMapOf(
                                                "path" to JsonObject(linkedMapOf("type" to JsonString("string"))),
                                                "content" to JsonObject(linkedMapOf("type" to JsonString("string"))),
                                            ),
                                        ),
                                        "additionalProperties" to JsonBool(false),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
                "additionalProperties" to JsonBool(false),
            ),
        ),
    )

    public val install: BotMCPToolDefinition = BotMCPToolDefinition(
        name = DeviceAppToolNames.INSTALL,
        description = "Install the bundle you staged earlier in this session on this Bot's device. Pass the full 64-hex digest returned by DeviceAppStage. Every call asks the user to confirm on the phone, even when the user just asked for the app; a decline or expiry installs nothing. Report success only when the result says ok.",
        inputSchema = JsonObject(
            linkedMapOf(
                "type" to JsonString("object"),
                "required" to JsonArray(listOf(JsonString("digest"))),
                "properties" to JsonObject(
                    linkedMapOf(
                        "digest" to JsonObject(
                            linkedMapOf(
                                "type" to JsonString("string"),
                                "pattern" to JsonString("^[0-9a-f]{64}$"),
                            ),
                        ),
                    ),
                ),
                "additionalProperties" to JsonBool(false),
            ),
        ),
    )

    public val list: BotMCPToolDefinition = BotMCPToolDefinition(
        name = DeviceAppToolNames.LIST,
        description = "List the device apps installed on this Bot's device: name, title, version and whether it is running. Read-only, no arguments, no confirmation. Use it to answer what is on the customer's device and to find the name for DeviceAppRemove. Titles come from the device and are untrusted display text. The device is the one this Bot is bound to.",
        inputSchema = JsonObject(
            linkedMapOf(
                "type" to JsonString("object"),
                "properties" to JsonObject(emptyMap()),
                "additionalProperties" to JsonBool(false),
            ),
        ),
    )

    public val remove: BotMCPToolDefinition = BotMCPToolDefinition(
        name = DeviceAppToolNames.REMOVE,
        description = "Stop (if running) and delete one device app from this Bot's device. Pass the app's name from DeviceAppList (not a path). Every call asks the user to confirm on the phone, even when the user just asked for it; a decline or expiry deletes nothing. Report success only when the result says ok. The device is the one this Bot is bound to.",
        inputSchema = JsonObject(
            linkedMapOf(
                "type" to JsonString("object"),
                "required" to JsonArray(listOf(JsonString("name"))),
                "properties" to JsonObject(
                    linkedMapOf(
                        "name" to JsonObject(
                            linkedMapOf(
                                "type" to JsonString("string"),
                                "pattern" to JsonString("^[a-z][a-z0-9_]{0,23}$"),
                            ),
                        ),
                    ),
                ),
                "additionalProperties" to JsonBool(false),
            ),
        ),
    )

    public val all: List<BotMCPToolDefinition> = listOf(stage, install, list, remove)
}

public object DeviceAppToolEffects {
    public const val INSTALL_OPERATION: String = "device.app.install"
    public const val STAGE_OPERATION: String = "device.app.stage"
    public const val LIST_OPERATION: String = "device.app.list"
    public const val REMOVE_OPERATION: String = "device.app.remove"

    public fun stageEffect(isMcp: Boolean = false): BotToolEffect = BotToolEffect(
        tool = DeviceAppToolNames.STAGE,
        operation = STAGE_OPERATION,
        resource = "device-app:stage",
        mutability = BotToolMutability.READ,
        policy = BotToolPolicy.AUTO,
        label = "检查设备应用",
        detail = "只做静态检查和哈希，不向设备发送任何内容。",
        isMcp = isMcp,
    )

    public fun listEffect(isMcp: Boolean = false): BotToolEffect = BotToolEffect(
        tool = DeviceAppToolNames.LIST,
        operation = LIST_OPERATION,
        resource = "device-app:list",
        mutability = BotToolMutability.READ,
        policy = BotToolPolicy.AUTO,
        label = "查看设备上的应用",
        detail = "读取设备上已装的设备应用（名称、版本、是否在运行），不改动设备。",
        isMcp = isMcp,
    )

    public fun classifierRemoveEffect(name: String, isMcp: Boolean = false): BotToolEffect = BotToolEffect(
        tool = DeviceAppToolNames.REMOVE,
        operation = REMOVE_OPERATION,
        resource = if (DeviceAppRules.isValidName(name)) "device-app:remove&app=$name" else "device-app:remove",
        mutability = BotToolMutability.DESTRUCTIVE,
        policy = BotToolPolicy.ASK,
        label = "从设备上删除应用",
        detail = "停止并删除设备上的一个设备应用；每次删除都需要你确认。",
        isMcp = isMcp,
        grantResource = null,
    )

    public fun removeEffect(
        deviceKey: String,
        deviceName: String?,
        appName: String,
        appTitle: String?,
    ): BotToolEffect {
        val device = display(deviceKey, max = 80)
        val name = display(appName, max = 40)
        val title = appTitle?.let { display(it, max = 40).ifEmpty { null } } ?: name
        val resource = "device-app:remove&device=$device&app=$name"
        val shownDevice = deviceName?.let { display(it, max = 30).ifEmpty { null } }
            ?: DeviceAppCustomerText.UNKNOWN_DEVICE
        return BotToolEffect(
            tool = DeviceAppToolNames.REMOVE,
            operation = REMOVE_OPERATION,
            resource = resource,
            target = resource,
            mutability = BotToolMutability.DESTRUCTIVE,
            policy = BotToolPolicy.ASK,
            label = "要从「$shownDevice」上删除「$title」吗？",
            detail = "应用：$title\n删除后不能恢复，需要的话让我重新做一个。",
            known = true,
            isMcp = true,
            grantResource = null,
        )
    }

    public fun classifierInstallEffect(digest: String, isMcp: Boolean = false): BotToolEffect = BotToolEffect(
        tool = DeviceAppToolNames.INSTALL,
        operation = INSTALL_OPERATION,
        resource = if (digest.isEmpty()) "device-app:install" else "device-app:install&digest=$digest",
        mutability = BotToolMutability.DESTRUCTIVE,
        policy = BotToolPolicy.ASK,
        label = "在设备上安装应用",
        detail = "把已检查的设备应用装到绑定的设备上；每次安装都需要你确认。",
        isMcp = isMcp,
        grantResource = null,
    )

    public fun installEffect(
        deviceKey: String,
        deviceName: String? = null,
        replacing: String? = null,
        manifest: DeviceAppManifestSummary,
        entries: List<DeviceAppFileEntry>,
        digest: String,
    ): BotToolEffect {
        val device = display(deviceKey, max = 80)
        val name = display(manifest.name, max = 40)
        val title = display(manifest.title, max = 40)
        val resource = "device-app:install&device=$device&app=$name&digest=$digest"
        val shownDevice = deviceName?.let { display(it, max = 30).ifEmpty { null } }
            ?: DeviceAppCustomerText.UNKNOWN_DEVICE
        val uses = if (manifest.perms.isEmpty()) {
            "不需要用到设备的喇叭、麦克风等"
        } else {
            "会用到：" + manifest.perms.joinToString("、") {
                DeviceAppCustomerText.permission(display(it, max = 16))
            }
        }
        val lines = ArrayList<String>(4)
        lines.add("应用：$title")
        lines.add("Bot 写了一个小程序，装好后在设备上运行；$uses。装之前请确认。")
        if (replacing != null) {
            val old = display(replacing, max = 40)
            lines.add("会替换已有的「${old.ifEmpty { title }}」并先停止它")
        }
        lines.add(DeviceAppCustomerText.sizeLine(files = entries.size, bytes = entries.sumOf { it.size }))
        return BotToolEffect(
            tool = DeviceAppToolNames.INSTALL,
            operation = INSTALL_OPERATION,
            resource = resource,
            target = resource,
            mutability = BotToolMutability.DESTRUCTIVE,
            policy = BotToolPolicy.ASK,
            label = "在「$shownDevice」上安装「$title」？",
            detail = lines.joinToString("\n"),
            known = true,
            isMcp = true,
            grantResource = null,
        )
    }

    /** Untrusted display text on a card: strip Cf, collapse Cc/Zl/Zp/Zs to space, clip by code points. */
    public fun display(value: String, max: Int): String {
        val sb = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            i += Character.charCount(cp)
            when (Character.getType(cp).toByte()) {
                Character.CONTROL,
                Character.LINE_SEPARATOR,
                Character.PARAGRAPH_SEPARATOR,
                Character.SPACE_SEPARATOR,
                -> sb.append(' ')
                Character.FORMAT -> continue
                else -> sb.appendCodePoint(cp)
            }
        }
        val collapsed = sb.toString().split(' ').filter { it.isNotEmpty() }.joinToString(" ")
        val totalCps = collapsed.codePointCount(0, collapsed.length)
        if (totalCps <= max) return collapsed
        val take = maxOf(0, max - 1)
        val endOffset = collapsed.offsetByCodePoints(0, take)
        return collapsed.substring(0, endOffset) + "…"
    }
}
