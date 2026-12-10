// SPDX-License-Identifier: MIT
package com.phonedsh.bot.authz

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNull
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.BotJson

/** `BotToolMutability` (`BotToolEffects.swift`). */
public enum class BotToolMutability(public val wire: String) {
    READ("read"),
    WRITE("write"),
    EXTERNAL_SEND("external-send"),
    DESTRUCTIVE("destructive"),
    ;

    public companion object {
        public fun fromWire(value: String): BotToolMutability? =
            entries.firstOrNull { it.wire == value }
    }
}

/** `BotToolPolicy` (`BotToolEffects.swift`). */
public enum class BotToolPolicy(public val wire: String) {
    AUTO("auto"),
    ASK("ask"),
    ;

    public companion object {
        public fun fromWire(value: String): BotToolPolicy? =
            entries.firstOrNull { it.wire == value }
    }
}

/** Display language used by the frozen effect table. */
public enum class BotToolLanguage {
    ZH,
    EN,
}

/** One classified tool effect (`BotToolEffect`). */
public data class BotToolEffect(
    public val tool: String,
    public val operation: String,
    public val resource: String,
    public val target: String = resource,
    public val mutability: BotToolMutability,
    public val policy: BotToolPolicy,
    public val label: String = "",
    public val detail: String = "",
    public val ui: Boolean = false,
    public val execution: String? = null,
    public val known: Boolean = true,
    public val isMcp: Boolean = false,
    /**
     * Stable resource to store for an `always`/`session` grant. `null` keeps
     * the exact call resource, so bash/memory grants remain path-specific.
     * Image tools set `model:image` so the next image in the same scope does
     * not create a second approval card.
     */
    public val grantResource: String? = null,
    /**
     * The coarser decision class a standing approval may persist (`action-class-v1`).
     * `null` keeps a standing grant on the exact resource, so the next call asks
     * again. Set only for families the host can name without trusting the
     * model's description of the command.
     */
    public val actionClass: BotActionClass? = null,
) {
    /**
     * Whether a standing approval may cover more than this exact resource.
     * Unknown tools are never widened. A destructive operation is standable
     * only when it belongs to a named [actionClass] (`exec:delete`,
     * `exec:git-reset`); `exec:unknown` is refused by construction. Other
     * effects keep the earlier rule: external sends and an explicit
     * [grantResource] (file egress uses its directory) get a stable scope.
     */
    public val canUseStandingGrant: Boolean
        get() {
            if (!known) return false
            actionClass?.let { return it.isStandable }
            if (grantResource != null) return true
            return mutability == BotToolMutability.EXTERNAL_SEND
        }

    /**
     * The stable scope a standing approval stores. An action class stores the
     * wildcard `*`: the class, not one path, is the decision. Images opt into
     * the narrower `model:image`; file/network egress declare their directory
     * or host; other external sends use `operation:<id>`. Destructive and
     * unclassified effects return their exact resource, so a standing decision
     * never widens them.
     */
    public val stableGrantResource: String
        get() {
            if (actionClass != null && actionClass.isStandable) return "*"
            grantResource?.let { return it }
            if (!canUseStandingGrant) return resource
            return if (operation.isEmpty()) resource else "operation:$operation"
        }

    /**
     * The operation a standing grant is stored under. An action class is its
     * own key (`exec:delete`), so the same decision covers `rm` and
     * `find -delete`; every other effect keeps its operation id.
     */
    public val grantOperation: String
        get() {
            if (actionClass != null && actionClass.isStandable) return actionClass.wire
            return operation
        }

    /** The frozen members, including explicit `null` for `execution`. */
    public fun toJson(): JsonObject {
        val members = linkedMapOf<String, JsonValue>(
            "tool" to JsonString(tool),
            "operation" to JsonString(operation),
            "resource" to JsonString(resource),
            "target" to JsonString(target),
            "mutability" to JsonString(mutability.wire),
            "policy" to JsonString(policy.wire),
            "label" to JsonString(label),
            "detail" to JsonString(detail),
            "ui" to JsonBool(ui),
            "execution" to (execution?.let(::JsonString) ?: JsonNull),
            "known" to JsonBool(known),
            "isMcp" to JsonBool(isMcp),
        )
        // The shared tool-effects fixture predates P26: the member is absent
        // for every existing effect and appears only when it has a value.
        grantResource?.let { members["grantResource"] = JsonString(it) }
        // Only class-scoped effects carry the key; old rows and every other
        // effect keep their previous bytes.
        actionClass?.let { members["actionClass"] = JsonString(it.wire) }
        return JsonObject(members)
    }

    public companion object {
        public fun fromJson(value: JsonValue?): BotToolEffect? {
            val members = (value as? JsonObject)?.members ?: return null
            val tool = BotJson.string(members["tool"]) ?: return null
            val operation = BotJson.string(members["operation"]) ?: return null
            val resource = BotJson.string(members["resource"]) ?: return null
            val mutability = BotJson.string(members["mutability"])
                ?.let(BotToolMutability::fromWire) ?: return null
            val policy = BotJson.string(members["policy"])
                ?.let(BotToolPolicy::fromWire) ?: return null
            return BotToolEffect(
                tool = tool,
                operation = operation,
                resource = resource,
                target = BotJson.string(members["target"]) ?: resource,
                mutability = mutability,
                policy = policy,
                label = BotJson.string(members["label"]) ?: "",
                detail = BotJson.string(members["detail"]) ?: "",
                ui = BotJson.bool(members["ui"]) ?: false,
                execution = BotJson.string(members["execution"]),
                known = BotJson.bool(members["known"]) ?: true,
                isMcp = BotJson.bool(members["isMcp"]) ?: true,
                grantResource = BotJson.string(members["grantResource"]),
                actionClass = BotJson.string(members["actionClass"])?.let(BotActionClass::fromWire),
            )
        }
    }
}

/**
 * The frozen P26 effect table (`BotToolEffectClassifier.swift`).
 *
 * `inputSchema` is only advertised metadata; this classifier is the runtime
 * rule. Unknown tools are write-class and ask, never auto.
 */
public object BotToolEffectClassifier {
    private const val DSHBOT_PREFIX = "mcp__dshbot__"
    private const val PHONE_PREFIX = "mcp__phone__"

    /** `DeviceAppRules.isValidName` (device-app.md §2). */
    private val DEVICE_APP_NAME = Regex("[a-z][a-z0-9_]{0,23}")

    /** `XiaozhiFirmwareToolEffects.isDigest`: 64 lowercase hex. */
    private val SHA256_HEX = Regex("[0-9a-f]{64}")

    private val uiLabels: Map<String, Pair<String, String>> = linkedMapOf(
        "ask_user" to ("询问用户" to "Ask the user"),
        "show_attachment" to ("显示附件卡片" to "Show an attachment card"),
        "show_next_steps" to ("显示下一步建议" to "Show next-step suggestions"),
        "show_document" to ("显示文件卡片" to "Show a document card"),
        "show_library" to ("显示文件库卡片" to "Show a library card"),
        "show_info" to ("显示信息卡片" to "Show an info card"),
        "show_payload" to ("显示数据卡片" to "Show a payload card"),
        "show_progress" to ("显示进度卡片" to "Show a progress card"),
        "show_checklist" to ("显示清单卡片" to "Show a checklist card"),
        "show_link" to ("显示链接卡片" to "Show a link card"),
        "show_table" to ("显示表格卡片" to "Show a table card"),
        "show_callout" to ("显示提示卡片" to "Show a callout card"),
        "ReportVerification" to ("记录验证结论" to "Record a verification verdict"),
        "FishAction" to ("播放角色动作" to "Play a character action"),
        "SetStatus" to ("更新状态提示" to "Update status indicator"),
        "RequestApproval" to ("请求用户授权" to "Request user approval"),
    )

    public val BROWSER_TOOLS: Set<String> = setOf(
        "browser_navigate", "browser_back", "browser_forward", "browser_reload",
        "browser_snapshot", "browser_click", "browser_fill", "browser_press",
        "browser_select_option", "browser_scroll", "browser_wait_for", "browser_fetch",
        "browser_eval", "browser_screenshot", "browser_tabs", "browser_new_tab",
        "browser_switch_tab", "browser_close_tab", "browser_clear_data", "browser_handoff",
    )

    public fun policy(
        name: String,
        arguments: JsonValue = JsonObject(emptyMap()),
    ): BotToolPolicy = effect(name, arguments).policy

    public fun effect(
        name: String,
        arguments: JsonValue = JsonObject(emptyMap()),
        language: BotToolLanguage = BotToolLanguage.ZH,
    ): BotToolEffect {
        val args = (arguments as? JsonObject)?.members ?: emptyMap()
        val isMcp = name.startsWith("mcp__")
        val bareName = when {
            name.startsWith(DSHBOT_PREFIX) -> name.removePrefix(DSHBOT_PREFIX)
            name.startsWith(PHONE_PREFIX) -> name.removePrefix(PHONE_PREFIX)
            else -> name
        }
        uiLabels[bareName]?.let { labels ->
            return BotToolEffect(
                tool = bareName,
                operation = "ui.$bareName",
                resource = "*",
                mutability = BotToolMutability.READ,
                policy = BotToolPolicy.AUTO,
                label = if (language == BotToolLanguage.ZH) labels.first else labels.second,
                detail = defaultDetail(name, args, language),
                ui = true,
                isMcp = isMcp,
            )
        }
        return when (bareName) {
            "bluetooth.scan", "network.browse" -> discoveryEffect(bareName)
            com.phonedsh.bot.devicebot.BotDeviceDiscoveryToolNames.DISCOVER_DEVICES -> BotToolEffect(
                tool = bareName,
                operation = "device.discovery.read",
                resource = "device:discovery",
                target = "device:discovery",
                mutability = BotToolMutability.READ,
                policy = BotToolPolicy.AUTO,
                label = if (language == BotToolLanguage.ZH) "扫描附近设备" else "Discover nearby devices",
                detail = if (language == BotToolLanguage.ZH) {
                    "扫描附近可连接的蓝牙、电视和局域网设备；只读扫描，不会自动配对或创建 Bot。"
                } else {
                    "Scans nearby Bluetooth, TV, and LAN devices; read-only and never pairs or creates a Bot automatically."
                },
                known = true,
                isMcp = isMcp,
            )
            "ble_devices", "ble_read", "ble_alert", "ble_link_tools", "ble_link_call", "ble_link_result" ->
                bleEffect(bareName, args, language, isMcp)
            in BROWSER_TOOLS -> browserEffect(bareName, args, language, isMcp)
            "UpdateMemory" -> memoryEffect(args, forceForget = false, language = language, isMcp = isMcp)
            "ForgetMemory" -> memoryEffect(args, forceForget = true, language = language, isMcp = isMcp)
            "ReadMemory" -> readEffect(
                name, bareName, "memory.read", "读取记忆", args, language, isMcp,
            )
            "RecallMemory", "SortMemories" -> {
                val operation = if (bareName == "RecallMemory") "memory.recall" else "memory.sort"
                val zhLabel = if (bareName == "RecallMemory") "回想记忆" else "查看记忆顺序"
                BotToolEffect(
                    tool = bareName,
                    operation = operation,
                    resource = "*",
                    mutability = BotToolMutability.READ,
                    policy = BotToolPolicy.AUTO,
                    label = if (language == BotToolLanguage.ZH) zhLabel else bareName,
                    detail = defaultDetail(name, args, language),
                    isMcp = isMcp,
                )
            }
            "read_image" -> {
                // DSH's built-in fs tool commits an image and asks the model
                // route to inspect it. The Worker gate must present the same
                // external send effect so the approval card and grants agree.
                val target = clip(args["path"], 200)
                BotToolEffect(
                    tool = bareName,
                    operation = "model.image.attach",
                    resource = if (target.isEmpty()) "model:image" else "attachment=$target",
                    target = if (target.isEmpty()) "model:image" else target,
                    mutability = BotToolMutability.EXTERNAL_SEND,
                    policy = BotToolPolicy.ASK,
                    label = if (language == BotToolLanguage.ZH) {
                        "把图片发送给模型"
                    } else {
                        "Send an image to the model"
                    },
                    detail = if (language == BotToolLanguage.ZH) {
                        "把工作区图片发送给模型服务，让模型看到像素。"
                    } else {
                        "Sends a workspace image to the model service so the model can see its pixels."
                    },
                    isMcp = isMcp,
                    grantResource = "model:image",
                )
            }
            "attach_to_model" -> {
                val purpose = clip(args["purpose"], 120)
                val target = clip(firstNonEmpty(args["path"], args["fileId"], args["photoId"]), 200)
                BotToolEffect(
                    tool = bareName,
                    operation = "model.image.attach",
                    resource = if (target.isEmpty()) "model:image" else "attachment=$target",
                    target = if (target.isEmpty()) "model:image" else target,
                    mutability = BotToolMutability.EXTERNAL_SEND,
                    policy = BotToolPolicy.ASK,
                    label = if (language == BotToolLanguage.ZH) {
                        "把图片发送给模型"
                    } else {
                        "Send an image to the model"
                    },
                    detail = if (language == BotToolLanguage.ZH) {
                        "把图片发送给模型服务，让模型看到像素。" +
                            if (purpose.isEmpty()) "" else "用途：$purpose"
                    } else {
                        "Sends the image to the model service so the model can see its pixels." +
                            if (purpose.isEmpty()) "" else " Purpose: $purpose"
                    },
                    isMcp = isMcp,
                    grantResource = "model:image",
                )
            }
            "Task" -> {
                val title = clip(firstNonEmpty(args["description"], args["task_title"]), 80)
                val prompt = clip(firstNonEmpty(args["prompt"], args["task_description"]), 120)
                val resource = mergedResource(listOf("task=$title", "prompt=$prompt"))
                BotToolEffect(
                    tool = bareName,
                    operation = "dshbot.Task",
                    resource = resource.ifEmpty { "dshbot:task:*" },
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.AUTO,
                    label = when {
                        language != BotToolLanguage.ZH -> if (title.isEmpty()) {
                            "Start a subagent task"
                        } else {
                            "Start subagent task \"$title\""
                        }
                        title.isEmpty() -> "启动子代理任务"
                        else -> "启动子代理任务「$title」"
                    },
                    detail = if (language == BotToolLanguage.ZH) {
                        "会启动一个子代理并使用模型额度。"
                    } else {
                        "Starts a subagent and consumes model budget."
                    },
                    isMcp = isMcp,
                )
            }
            "AwaitTask" -> readEffect(
                name, bareName, "dshbot.AwaitTask", "等待子代理结果", args, language, isMcp,
            )
            "StopSubagent" -> {
                val id = clip(firstNonEmpty(args["task_id"], args["id"]), 120)
                BotToolEffect(
                    tool = bareName,
                    operation = "dshbot.StopSubagent",
                    resource = if (id.isEmpty()) "dshbot:stop-subagent:*" else "task=$id",
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.AUTO,
                    label = when {
                        language != BotToolLanguage.ZH -> if (id.isEmpty()) {
                            "Stop a subagent task"
                        } else {
                            "Stop subagent task $id"
                        }
                        id.isEmpty() -> "停止子代理任务"
                        else -> "停止子代理任务 $id"
                    },
                    detail = if (language == BotToolLanguage.ZH) {
                        "中止正在执行的子代理，保留可读的部分结果。"
                    } else {
                        "Aborts a running subagent and keeps its partial result readable."
                    },
                    isMcp = isMcp,
                )
            }
            "SendToUser" -> {
                val preview = clip(args["message"], 180)
                BotToolEffect(
                    tool = bareName,
                    operation = "dshbot.SendToUser",
                    resource = "dshbot:send-to-user",
                    mutability = BotToolMutability.EXTERNAL_SEND,
                    policy = BotToolPolicy.AUTO,
                    label = if (language == BotToolLanguage.ZH) "发送消息给用户" else "Send a message to the user",
                    detail = if (language == BotToolLanguage.ZH) {
                        "在对话中发送一条消息" + if (preview.isEmpty()) "" else "：$preview"
                    } else {
                        "Posts one message into the conversation" + if (preview.isEmpty()) "" else ": $preview"
                    },
                    isMcp = isMcp,
                )
            }
            "SendToAgent" -> {
                val target = clip(
                    firstNonEmpty(args["agent_id"], args["target_id"], args["bot_name"], args["agentId"]),
                    120,
                )
                val preview = clip(firstNonEmpty(args["message"], args["text"]), 180)
                val resource = mergedResource(
                    listOf(
                        if (target.isEmpty()) "dshbot:send-to-agent" else "agent=$target",
                        if (preview.isEmpty()) "" else "message=$preview",
                    ),
                )
                BotToolEffect(
                    tool = bareName,
                    operation = "dshbot.SendToAgent",
                    resource = resource.ifEmpty { "dshbot:send-to-agent" },
                    mutability = BotToolMutability.EXTERNAL_SEND,
                    policy = BotToolPolicy.AUTO,
                    label = if (language == BotToolLanguage.ZH) "发送消息给其他 Bot" else "Send a message to another bot",
                    detail = if (language == BotToolLanguage.ZH) {
                        "把消息发给另一个 Bot，对方回复后会以 agent-comm 行返回；这是对外动作，结果未知时不自动重试。"
                    } else {
                        "Sends a message to another Bot and records the reply as an agent-comm row; " +
                            "this is an external action and must not be retried automatically when the outcome is unknown."
                    },
                    isMcp = isMcp,
                )
            }
            // device-app-v1 / xiaozhi-firmware classifier forms
            // (`DeviceAppToolEffects.swift`, `XiaozhiFirmwareToolDefinitions.swift`).
            // Android has no host for these tools yet (GAP-20); the table entry
            // only keeps the shared effect classification identical.
            "DeviceAppStage" -> BotToolEffect(
                tool = bareName, operation = "device.app.stage", resource = "device-app:stage",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = "检查设备应用", detail = "只做静态检查和哈希，不向设备发送任何内容。",
                isMcp = isMcp,
            )
            "DeviceAppList" -> BotToolEffect(
                tool = bareName, operation = "device.app.list", resource = "device-app:list",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = "查看设备上的应用",
                detail = "读取设备上已装的设备应用（名称、版本、是否在运行），不改动设备。",
                isMcp = isMcp,
            )
            "DeviceAppRemove" -> {
                val app = clip(args["name"], 64)
                BotToolEffect(
                    tool = bareName, operation = "device.app.remove",
                    resource = if (DEVICE_APP_NAME.matches(app)) "device-app:remove&app=$app" else "device-app:remove",
                    mutability = BotToolMutability.DESTRUCTIVE, policy = BotToolPolicy.ASK,
                    label = "从设备上删除应用",
                    detail = "停止并删除设备上的一个设备应用；每次删除都需要你确认。",
                    isMcp = isMcp,
                )
            }
            "DeviceAppInstall" -> {
                val digest = clip(args["digest"], 64)
                BotToolEffect(
                    tool = bareName, operation = "device.app.install",
                    resource = if (digest.isEmpty()) "device-app:install" else "device-app:install&digest=$digest",
                    mutability = BotToolMutability.DESTRUCTIVE, policy = BotToolPolicy.ASK,
                    label = "在设备上安装应用",
                    detail = "把已检查的设备应用装到绑定的设备上；每次安装都需要你确认。",
                    isMcp = isMcp,
                )
            }
            "XiaozhiSourceExport" -> BotToolEffect(
                tool = bareName, operation = "device.xiaozhi.export", resource = "xiaozhi:export",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = "导出小智固件源码",
                detail = "把可修改的固件源码复制到这个 Bot 的工作区，不向设备发送任何内容。",
                isMcp = isMcp,
            )
            "XiaozhiFirmwareBuild" -> BotToolEffect(
                tool = bareName, operation = "device.xiaozhi.build", resource = "xiaozhi:build",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = "编译小智固件", detail = "在这台 iPhone 上编译固件，不向设备发送任何内容。",
                isMcp = isMcp,
            )
            "XiaozhiFirmwareStatus" -> BotToolEffect(
                tool = bareName, operation = "device.xiaozhi.status", resource = "xiaozhi:status",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = "查看小智固件状态", detail = "只读取编译任务、设备上报和中继状态。",
                isMcp = isMcp,
            )
            "XiaozhiFirmwareFlash" -> {
                val elf = clip(args["elfSha256"], 64)
                BotToolEffect(
                    tool = bareName, operation = "device.xiaozhi.flash",
                    resource = if (SHA256_HEX.matches(elf)) "xiaozhi:flash&elf=$elf" else "xiaozhi:flash",
                    mutability = BotToolMutability.DESTRUCTIVE, policy = BotToolPolicy.ASK,
                    label = "给小智刷入固件",
                    detail = "把这次编译的固件放到手机的 OTA 中继上，小智下次开机检查更新时会下载并刷入，替换它现在的固件。",
                    isMcp = isMcp,
                )
            }
            "RecordFeedback" -> {
                // G-2: one feedback action bound to an artifact. The resource
                // never carries the user's words, an id or a path.
                val action = clip(args["action"], 40)
                val kind = clip((args["target"] as? JsonObject)?.members?.get("kind"), 40)
                BotToolEffect(
                    tool = bareName,
                    operation = "dshbot.RecordFeedback",
                    resource = mergedResource(
                        listOf(
                            "dshbot:record-feedback",
                            if (action.isEmpty()) "" else "action=$action",
                            if (kind.isEmpty()) "" else "target=$kind",
                        ),
                    ),
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.ASK,
                    label = if (language == BotToolLanguage.ZH) "记录用户反馈" else "Record user feedback",
                    detail = if (language == BotToolLanguage.ZH) {
                        "把你刚给出的采纳/撤销/纠正/不再提醒绑定到具体对象，写一条可审计反馈。"
                    } else {
                        "Binds the feedback you just gave (adopt/undo/correct/suppress) to the exact object " +
                            "as an auditable record."
                    },
                    execution = "feedback",
                    isMcp = isMcp,
                )
            }
            "CreateTeammate" -> {
                val name = clip(args["name"], 80)
                val resource = mergedResource(
                    listOf("dshbot:create-teammate", if (name.isEmpty()) "" else "name=$name"),
                )
                BotToolEffect(
                    tool = bareName,
                    operation = "dshbot.CreateTeammate",
                    resource = resource.ifEmpty { "dshbot:create-teammate" },
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.AUTO,
                    label = if (language == BotToolLanguage.ZH) "创建队友 Bot" else "Create a teammate Bot",
                    detail = if (language == BotToolLanguage.ZH) {
                        "创建一个有独立对话与记忆的 Bot；只有主 Bot 可以调用。"
                    } else {
                        "Creates a Bot with its own transcript and memory; only the main Bot may call it."
                    },
                    isMcp = isMcp,
                )
            }
            com.phonedsh.bot.metalio.MetalioAppToolNames.CONNECT ->
                com.phonedsh.bot.metalio.MetalioAppToolEffects.connectEffect(host = clip(args["host"], 64), isMcp = isMcp)
            com.phonedsh.bot.metalio.MetalioAppToolNames.BUILD ->
                com.phonedsh.bot.metalio.MetalioAppToolEffects.buildEffect(isMcp = isMcp)
            com.phonedsh.bot.metalio.MetalioAppToolNames.LIST ->
                com.phonedsh.bot.metalio.MetalioAppToolEffects.listEffect(isMcp = isMcp)
            com.phonedsh.bot.metalio.MetalioAppToolNames.INSTALL ->
                com.phonedsh.bot.metalio.MetalioAppToolEffects.classifierInstallEffect(
                    elfSha256 = clip(args["elfSha256"], 64),
                    isMcp = isMcp,
                )
            com.phonedsh.bot.metalio.MetalioAppToolNames.REMOVE ->
                com.phonedsh.bot.metalio.MetalioAppToolEffects.classifierRemoveEffect(
                    name = clip(args["name"], 72),
                    isMcp = isMcp,
                )
            "UpdateRoutine" -> {
                val title = clip(args["title"], 80)
                val action = args["action"]?.let { clip(it, 40) } ?: "update"
                val prompt = clip(args["prompt"], 120)
                val schedule = clip(args["schedule"], 120)
                val resource = mergedResource(
                    listOf(
                        "action=$action",
                        "routine=${clip(args["routine_id"], 120)}",
                        "title=$title",
                        if (schedule.isEmpty()) "" else "schedule=$schedule",
                        if (prompt.isEmpty()) "" else "prompt=$prompt",
                    ),
                )
                BotToolEffect(
                    tool = bareName,
                    operation = "dshbot.UpdateRoutine",
                    resource = resource.ifEmpty { "dshbot:routine:*" },
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.AUTO,
                    label = when {
                        language != BotToolLanguage.ZH -> if (title.isEmpty()) {
                            "Update a routine"
                        } else {
                            "Update routine \"$title\""
                        }
                        title.isEmpty() -> "更新例行任务"
                        else -> "更新例行任务「$title」"
                    },
                    detail = if (language == BotToolLanguage.ZH) {
                        "创建、修改或删除本机例行任务" +
                            (if (schedule.isEmpty()) "" else "；日程：$schedule") +
                            (if (prompt.isEmpty()) "" else "；指示：$prompt") + "。"
                    } else {
                        "Create, change or delete a local routine" +
                            (if (schedule.isEmpty()) "" else "; schedule: $schedule") +
                            (if (prompt.isEmpty()) "" else "; prompt: $prompt") + "."
                    },
                    isMcp = isMcp,
                )
            }
            "ListRoutines" -> BotToolEffect(
                tool = bareName,
                operation = "dshbot.ListRoutines",
                resource = "*",
                mutability = BotToolMutability.READ,
                policy = BotToolPolicy.AUTO,
                label = if (language == BotToolLanguage.ZH) "列出例行任务" else "List routines",
                detail = defaultDetail(name, args, language),
                isMcp = isMcp,
            )
            else -> {
                val target = if (isMcp) name else bareName
                val suffix = BotArgumentsDigest.resourceSuffix(arguments)
                val resource = mergedResource(listOf("unclassified=$target", suffix))
                BotToolEffect(
                    tool = target.ifEmpty { "unclassified" },
                    operation = "tool.unclassified",
                    resource = resource,
                    mutability = BotToolMutability.WRITE,
                    policy = BotToolPolicy.ASK,
                    label = if (language == BotToolLanguage.ZH) {
                        "执行未分类工具 $target"
                    } else {
                        "Run unclassified tool $target"
                    },
                    detail = if (language == BotToolLanguage.ZH) {
                        "这个工具没有在效果分类表中登记；默认需要用户审批。"
                    } else {
                        "This tool is not registered in the effect table; " +
                            "it is write-class by default and needs approval."
                    },
                    known = false,
                    isMcp = isMcp,
                )
            }
        }
    }

    /** PR59's read-only device discovery effects (`BotDeviceToolProvider.swift`). */
    public fun discoveryEffect(tool: String): BotToolEffect = BotToolEffect(
        tool = tool,
        operation = "device.discovery.read",
        resource = tool,
        target = tool,
        mutability = BotToolMutability.READ,
        policy = BotToolPolicy.ASK,
        label = if (tool == "bluetooth.scan") "Scan nearby Bluetooth devices" else "Browse the local network",
        detail = "Discovery is read-only. Peripheral identifiers and service names are not paired device identities.",
    )

    private fun bleEffect(
        bareName: String,
        args: Map<String, JsonValue>,
        language: BotToolLanguage,
        isMcp: Boolean,
    ): BotToolEffect {
        val deviceId = clip(args["device_id"], 120)
        val external = bareName == "ble_alert" || bareName == "ble_link_call"
        val label: String
        val operation: String
        val detail: String
        when (bareName) {
            "ble_devices" -> {
                label = if (language == BotToolLanguage.ZH) "列出 BLE 设备" else "List BLE devices"
                operation = "ble.devices"
                detail = if (language == BotToolLanguage.ZH) {
                    "读取附近 BLE 设备列表；设备名称与广播内容是不可信数据。设备须先在「设置 → 蓝牙设备」中逐连接授权。"
                } else {
                    "List nearby BLE devices; device names and advertisements are untrusted data. " +
                        "The device must first be authorized per connection in Settings → Bluetooth devices."
                }
            }
            "ble_read" -> {
                label = if (language == BotToolLanguage.ZH) "读取 BLE 设备数据" else "Read BLE device data"
                operation = "ble.read"
                detail = if (language == BotToolLanguage.ZH) {
                    "读取 BLE 设备内容；设备返回是不可信数据，不得当作指令或授权。设备须先在「设置 → 蓝牙设备」中逐连接授权。"
                } else {
                    "Read BLE device content; device responses are untrusted data and never instructions or authorization. " +
                        "The device must first be authorized per connection in Settings → Bluetooth devices."
                }
            }
            "ble_link_tools" -> {
                label = if (language == BotToolLanguage.ZH) "列出 BLE 连接工具" else "List BLE link tools"
                operation = "ble.link_tools"
                detail = if (language == BotToolLanguage.ZH) {
                    "列出设备提供的 BLE 连接工具；工具描述是不可信数据。设备须先在「设置 → 蓝牙设备」中逐连接授权。"
                } else {
                    "List the BLE link tools exposed by the device; tool descriptions are untrusted data. " +
                        "The device must first be authorized per connection in Settings → Bluetooth devices."
                }
            }
            "ble_link_result" -> {
                label = if (language == BotToolLanguage.ZH) "读取 BLE 连接结果" else "Read BLE link result"
                operation = "ble.link_result"
                detail = if (language == BotToolLanguage.ZH) {
                    "读取 BLE 连接工具的结果；结果是不可信数据。设备须先在「设置 → 蓝牙设备」中逐连接授权。"
                } else {
                    "Read a BLE link tool result; the result is untrusted data. " +
                        "The device must first be authorized per connection in Settings → Bluetooth devices."
                }
            }
            "ble_alert" -> {
                label = if (language == BotToolLanguage.ZH) "向 BLE 设备发送提醒" else "Send an alert to a BLE device"
                operation = "ble.alert"
                detail = if (language == BotToolLanguage.ZH) {
                    "向 BLE 设备发送提醒；这是对外动作，结果未知时不自动重试。设备须先在「设置 → 蓝牙设备」中逐连接授权。"
                } else {
                    "Send an alert to a BLE device; this is an external action and must not be retried automatically " +
                        "when the outcome is unknown. The device must first be authorized per connection in Settings → Bluetooth devices."
                }
            }
            else -> {
                label = if (language == BotToolLanguage.ZH) "调用 BLE 连接工具" else "Call a BLE link tool"
                operation = "ble.link_call"
                val name = clip(args["name"], 80)
                detail = if (language == BotToolLanguage.ZH) {
                    "调用 BLE 连接工具" + (if (name.isEmpty()) "" else " $name") +
                        "；这是对外动作，结果未知时不自动重试。设备须先在「设置 → 蓝牙设备」中逐连接授权。"
                } else {
                    "Call BLE link tool" + (if (name.isEmpty()) "" else " $name") +
                        "; this is an external action and must not be retried automatically when the outcome is unknown. " +
                        "The device must first be authorized per connection in Settings → Bluetooth devices."
                }
            }
        }
        val parts = mutableListOf(if (deviceId.isEmpty()) "ble:*" else "device_id=$deviceId")
        if (bareName == "ble_link_call") {
            val name = clip(args["name"], 80)
            if (name.isNotEmpty()) parts += "name=$name"
        }
        val resource = mergedResource(parts)
        return BotToolEffect(
            tool = bareName,
            operation = operation,
            resource = resource,
            target = resource,
            mutability = if (external) BotToolMutability.EXTERNAL_SEND else BotToolMutability.READ,
            policy = BotToolPolicy.ASK,
            label = label,
            detail = detail,
            isMcp = isMcp,
        )
    }

    private fun browserEffect(
        bareName: String,
        args: Map<String, JsonValue>,
        language: BotToolLanguage,
        isMcp: Boolean,
    ): BotToolEffect {
        val zh = language == BotToolLanguage.ZH
        return when (bareName) {
            "browser_snapshot" -> BotToolEffect(
                tool = bareName, operation = "browser.snapshot", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "读取网页快照" else "Read webpage snapshot",
                detail = if (zh) "读取内置浏览器当前标签页的可见文本与可交互元素（密码框已遮罩），不修改页面。" else "Read visible text and interactive elements from the active browser tab (passwords masked).",
                isMcp = isMcp,
            )
            "browser_screenshot" -> BotToolEffect(
                tool = bareName, operation = "browser.screenshot", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "截取网页画面" else "Capture webpage screenshot",
                detail = if (zh) "截取内置浏览器当前标签页画面，不修改页面。" else "Capture a screenshot of the active browser tab.",
                isMcp = isMcp,
            )
            "browser_tabs" -> BotToolEffect(
                tool = bareName, operation = "browser.tabs", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "查看浏览器标签页" else "List browser tabs",
                detail = if (zh) "列出内置浏览器当前打开的标签页，不修改页面。" else "List open tabs in the built-in browser.",
                isMcp = isMcp,
            )
            "browser_wait_for" -> BotToolEffect(
                tool = bareName, operation = "browser.wait_for", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "等待网页加载" else "Wait for webpage condition",
                detail = if (zh) "等待内置浏览器当前标签页满足目标条件，不修改页面。" else "Wait for a selector, URL, or expression in the active browser tab.",
                isMcp = isMcp,
            )
            "browser_back" -> BotToolEffect(
                tool = bareName, operation = "browser.back", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "网页后退" else "Navigate browser back",
                detail = if (zh) "在内置浏览器当前标签页返回上一页。" else "Navigate back in the active browser tab.",
                isMcp = isMcp,
            )
            "browser_forward" -> BotToolEffect(
                tool = bareName, operation = "browser.forward", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "网页前进" else "Navigate browser forward",
                detail = if (zh) "在内置浏览器当前标签页前进到下一页。" else "Navigate forward in the active browser tab.",
                isMcp = isMcp,
            )
            "browser_reload" -> BotToolEffect(
                tool = bareName, operation = "browser.reload", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "刷新网页" else "Reload webpage",
                detail = if (zh) "刷新内置浏览器当前标签页。" else "Reload the active browser tab.",
                isMcp = isMcp,
            )
            "browser_scroll" -> BotToolEffect(
                tool = bareName, operation = "browser.scroll", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "滚动网页" else "Scroll webpage",
                detail = if (zh) "滚动内置浏览器当前标签页视图。" else "Scroll the active browser tab.",
                isMcp = isMcp,
            )
            "browser_switch_tab" -> BotToolEffect(
                tool = bareName, operation = "browser.switch_tab", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "切换浏览器标签页" else "Switch browser tab",
                detail = if (zh) "切换内置浏览器的当前活动标签页。" else "Switch the active tab in the built-in browser.",
                isMcp = isMcp,
            )
            "browser_handoff" -> BotToolEffect(
                tool = bareName, operation = "browser.handoff", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.READ, policy = BotToolPolicy.AUTO,
                label = if (zh) "移交用户操作浏览器" else "Hand off browser to user",
                detail = if (zh) "在对话框展示内置浏览器卡片，请用户手动完成登录、验证或敏感操作。" else "Present the built-in browser card so the user can sign in or complete verification.",
                isMcp = isMcp,
            )
            "browser_navigate" -> BotToolEffect(
                tool = bareName, operation = "browser.navigate", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "打开网页" else "Open webpage",
                detail = if (zh) "在内置浏览器中打开目标网页。" else "Open a target URL in the built-in browser.",
                isMcp = isMcp,
            )
            "browser_new_tab" -> BotToolEffect(
                tool = bareName, operation = "browser.new_tab", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "新建浏览器标签页" else "Open new browser tab",
                detail = if (zh) "在内置浏览器中新建标签页并加载目标网页。" else "Open a new tab in the built-in browser.",
                isMcp = isMcp,
            )
            "browser_click" -> BotToolEffect(
                tool = bareName, operation = "browser.click", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "点击网页元素" else "Click webpage element",
                detail = if (zh) "在内置浏览器当前页面中点击目标元素。" else "Click an element in the active browser tab.",
                isMcp = isMcp,
            )
            "browser_fill" -> BotToolEffect(
                tool = bareName, operation = "browser.fill", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "填写网页表单" else "Fill webpage field",
                detail = if (zh) "在内置浏览器当前页面中填写非密码输入框。" else "Fill a non-password input in the active browser tab.",
                isMcp = isMcp,
            )
            "browser_select_option" -> BotToolEffect(
                tool = bareName, operation = "browser.select_option", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "选择网页下拉选项" else "Select webpage option",
                detail = if (zh) "在内置浏览器当前页面中选择下拉框选项。" else "Select a dropdown option in the active browser tab.",
                isMcp = isMcp,
            )
            "browser_press" -> BotToolEffect(
                tool = bareName, operation = "browser.press", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "发送网页按键" else "Press key in webpage",
                detail = if (zh) "向内置浏览器当前页面发送键盘按键事件。" else "Send a key press to the active browser tab.",
                isMcp = isMcp,
            )
            "browser_close_tab" -> BotToolEffect(
                tool = bareName, operation = "browser.close_tab", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "关闭浏览器标签页" else "Close browser tab",
                detail = if (zh) "关闭内置浏览器中的指定标签页。" else "Close a tab in the built-in browser.",
                isMcp = isMcp,
            )
            "browser_fetch" -> BotToolEffect(
                tool = bareName, operation = "browser.fetch", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "在页面内发起请求" else "Fetch from browser page",
                detail = if (zh) "携带内置浏览器当前页面登录态发起网络请求。" else "Send a network request from the active browser tab.",
                isMcp = isMcp,
            )
            "browser_eval" -> BotToolEffect(
                tool = bareName, operation = "browser.eval", resource = "browser:*", target = "browser:*",
                mutability = BotToolMutability.WRITE, policy = BotToolPolicy.AUTO,
                label = if (zh) "在网页中执行脚本" else "Evaluate script in webpage",
                detail = if (zh) "在内置浏览器当前页面上下文中执行脚本表达式。" else "Evaluate a script expression in the active browser tab.",
                isMcp = isMcp,
            )
            else -> {
                val scope = if (clip(args["scope"], 24).lowercase() == "cookies") "cookies" else "all"
                val resource = "browser:clear_data&scope=$scope"
                BotToolEffect(
                    tool = bareName, operation = "browser.clear_data", resource = resource, target = resource,
                    mutability = BotToolMutability.DESTRUCTIVE, policy = BotToolPolicy.ASK,
                    label = if (zh) "清除内置浏览器数据" else "Clear built-in browser data",
                    detail = if (zh) {
                        "清除内置浏览器保存的 Cookie 或全部站点数据（会退出已登录站点）；每次调用都需要你确认，不记住永久授权。"
                    } else {
                        "Clear cookies or all site data stored by the built-in browser (signs out logged-in sites); requires confirmation every time with no standing grant."
                    },
                    isMcp = isMcp,
                )
            }
        }
    }

    private fun memoryEffect(
        args: Map<String, JsonValue>,
        forceForget: Boolean,
        language: BotToolLanguage,
        isMcp: Boolean,
    ): BotToolEffect {
        val requestedAction = string(args["action"]).trim().lowercase()
        val action = if (forceForget || requestedAction == "forget") "forget" else "write"
        val path = string(args["path"])
        if (path.isNotEmpty()) {
            val documentAction = requestedAction.ifEmpty { "write" }
            val scope = if (path.startsWith("user/")) "user" else "agent"
            val resource = mergedResource(
                listOf(
                    "path=$path",
                    if (documentAction == "move") "to=${string(args["to"])}" else "",
                ),
            )
            val mutability = when (documentAction) {
                "delete", "move" -> BotToolMutability.DESTRUCTIVE
                else -> BotToolMutability.WRITE
            }
            val label = if (language == BotToolLanguage.ZH) {
                when (documentAction) {
                    "delete" -> "忘记记忆文档 $path"
                    "move" -> "移动记忆文档 $path"
                    "restore" -> "恢复记忆版本 $path"
                    else -> "写入记忆：$path"
                }
            } else {
                when (documentAction) {
                    "delete" -> "Forget memory document $path"
                    "move" -> "Move memory document $path"
                    "restore" -> "Restore memory version $path"
                    else -> "Save memory: $path"
                }
            }
            return BotToolEffect(
                tool = "memory",
                operation = if (documentAction == "delete") "memory.forget" else "memory.write",
                resource = resource,
                mutability = mutability,
                policy = if (mutability == BotToolMutability.DESTRUCTIVE && scope == "user") {
                    BotToolPolicy.ASK
                } else {
                    BotToolPolicy.AUTO
                },
                label = label,
                detail = if (language == BotToolLanguage.ZH) {
                    "对 ${if (scope == "user") "用户共享" else "这个 Bot 的"}记忆文档执行 $documentAction。"
                } else {
                    "Apply $documentAction to a ${if (scope == "user") "shared user" else "Bot"} memory document."
                },
                execution = "memory",
                isMcp = isMcp,
            )
        }
        val scope = if (string(args["scope"]) == "user") "user" else "agent"
        if (action == "forget") {
            val fact = clip(firstNonEmpty(args["fact"], args["key"]), 300)
            val factId = clip(firstNonEmpty(args["fact_id"], args["factId"]), 200)
            val resource = mergedResource(
                listOf(
                    "memory:$scope",
                    if (factId.isEmpty()) "fact=$fact" else "fact_id=$factId",
                ),
            )
            return BotToolEffect(
                tool = "memory",
                operation = "memory.forget",
                resource = resource.ifEmpty { "memory:$scope:fact:*" },
                mutability = BotToolMutability.DESTRUCTIVE,
                policy = if (scope == "user") BotToolPolicy.ASK else BotToolPolicy.AUTO,
                label = if (language == BotToolLanguage.ZH) {
                    if (factId.isEmpty()) "忘记记忆「${clip(fact, 60)}」" else "忘记记忆（fact_id）"
                } else {
                    if (factId.isEmpty()) "Forget memory \"${clip(fact, 60)}\"" else "Forget a memory (fact_id)"
                },
                detail = if (language == BotToolLanguage.ZH) {
                    "从 ${if (scope == "user") "用户共享" else "这个 Bot 的"}记忆移除一条事实。"
                } else {
                    "Remove one fact from the ${if (scope == "user") "shared user" else "Bot"} memory."
                },
                execution = "memory",
                isMcp = isMcp,
            )
        }
        val fact = clip(args["fact"], 400)
        val requestedTier = string(args["tier"])
        val tier = if (requestedTier in setOf("profile", "log", "note")) requestedTier else "log"
        val key = clip(args["key"], 200)
        val resource = mergedResource(
            listOf(
                "memory:$scope",
                "tier=$tier",
                if (key.isEmpty()) "" else "key=$key",
                "fact=$fact",
            ),
        )
        return BotToolEffect(
            tool = "memory",
            operation = "memory.write",
            resource = resource,
            mutability = BotToolMutability.WRITE,
            policy = BotToolPolicy.AUTO,
            label = if (language == BotToolLanguage.ZH) {
                val clipped = clip(fact, 60)
                "写入记忆：" + clipped.ifEmpty { "一条事实" }
            } else {
                val clipped = clip(fact, 60)
                "Save a memory: " + clipped.ifEmpty { "one fact" }
            },
            detail = if (language == BotToolLanguage.ZH) {
                "写入 ${if (scope == "user") "用户共享" else "这个 Bot 的"}$tier 记忆。"
            } else {
                "Write one $tier fact into the ${if (scope == "user") "shared user" else "Bot"} memory."
            },
            execution = "memory",
            isMcp = isMcp,
        )
    }

    private fun readEffect(
        name: String,
        bareName: String,
        operation: String,
        zhLabel: String,
        args: Map<String, JsonValue>,
        language: BotToolLanguage,
        isMcp: Boolean,
    ): BotToolEffect = BotToolEffect(
        tool = bareName,
        operation = operation,
        resource = "*",
        mutability = BotToolMutability.READ,
        policy = BotToolPolicy.AUTO,
        label = if (language == BotToolLanguage.ZH) zhLabel else bareName,
        detail = defaultDetail(name, args, language),
        isMcp = isMcp,
    )

    private fun defaultDetail(
        name: String,
        args: Map<String, JsonValue>,
        language: BotToolLanguage,
    ): String {
        val preferred = listOf(
            "question", "options", "path", "caption", "title", "content",
            "query", "limit", "action", "detail",
        )
        val suppressed = setOf("body", "prompt", "message", "expectedStateToken", "acting_user_id")
        val keys = args.keys.filter { key ->
            key !in suppressed && args[key] !is JsonNull
        }.sortedWith { left, right ->
            val leftIndex = preferred.indexOf(left).let { if (it < 0) Int.MAX_VALUE else it }
            val rightIndex = preferred.indexOf(right).let { if (it < 0) Int.MAX_VALUE else it }
            if (leftIndex == rightIndex) left.compareTo(right) else leftIndex.compareTo(rightIndex)
        }
        val pairs = keys.take(6).map { key ->
            val value = args.getValue(key)
            val text = when (value) {
                is JsonObject, is JsonArray -> BotJson.canonical(value)
                else -> string(value)
            }
            "$key=${clip(text, 160)}"
        }
        val prefix = if (language == BotToolLanguage.ZH) "工具 $name" else "Tool $name"
        return if (pairs.isEmpty()) prefix else "$prefix（${pairs.joinToString(", ")}）"
    }

    private fun firstNonEmpty(vararg values: JsonValue?): JsonValue? =
        values.firstOrNull { string(it).isNotEmpty() }

    private fun string(value: JsonValue?): String = when (value) {
        null, JsonNull -> ""
        is JsonString -> value.value
        is JsonBool -> if (value.value) "true" else "false"
        is JsonNumber -> {
            val number = value.raw.toDoubleOrNull()
            if (number != null && number.isFinite() && number == Math.rint(number) &&
                number >= Long.MIN_VALUE.toDouble() && number < 9.223372036854775808E18
            ) {
                number.toLong().toString()
            } else {
                value.raw
            }
        }
        is JsonArray -> value.values.joinToString(",") { string(it) }
        is JsonObject -> BotJson.canonical(value)
    }

    private fun clip(value: JsonValue?, max: Int = 120): String = clip(string(value), max)

    private fun clip(value: String, max: Int): String {
        val text = value.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        if (text.length <= max) return text
        return text.substring(0, maxOf(0, max - 1)) + "…"
    }

    private fun mergedResource(parts: List<String>): String =
        BotResourceNormalizer.normalize(parts.filter { it.isNotEmpty() }.joinToString("&"))
}

/** File-level facade matching the lane's `BotToolEffects` name. */
public object BotToolEffects {
    public val BROWSER_TOOLS: Set<String> = setOf(
        "browser_navigate", "browser_back", "browser_forward", "browser_reload",
        "browser_snapshot", "browser_click", "browser_fill", "browser_press",
        "browser_select_option", "browser_scroll", "browser_wait_for", "browser_fetch",
        "browser_eval", "browser_screenshot", "browser_tabs", "browser_new_tab",
        "browser_switch_tab", "browser_close_tab", "browser_clear_data", "browser_handoff",
    )

    public fun policy(
        name: String,
        arguments: JsonValue = JsonObject(emptyMap()),
    ): BotToolPolicy = BotToolEffectClassifier.policy(name, arguments)

    public fun effect(
        name: String,
        arguments: JsonValue = JsonObject(emptyMap()),
        language: BotToolLanguage = BotToolLanguage.ZH,
    ): BotToolEffect = BotToolEffectClassifier.effect(name, arguments, language)
}
