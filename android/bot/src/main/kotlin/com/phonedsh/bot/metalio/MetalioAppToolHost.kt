// SPDX-License-Identifier: MIT
package com.phonedsh.bot.metalio

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.authz.BotApprovalOutcome
import com.phonedsh.bot.authz.BotToolEffect
import com.phonedsh.bot.gateway.BotGatewayPrincipal
import com.phonedsh.bot.mcp.BotMCPCallResult
import com.phonedsh.bot.session.BotSessionKind
import com.phonedsh.bot.wake.BotTurnAuthority
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Behaviour of the five P26 Metalio ELF app tools (`spec/device/v1/metalio-elf-app.md` §4).
 */
public class MetalioAppToolHost(
    private val deviceKey: suspend (botId: String) -> String?,
    private val connectDevice: suspend (MetalioConnectRequest) -> MetalioConnectOutcome,
    private val buildApp: suspend (MetalioBuildRequest) -> MetalioBuildOutcome,
    private val listApps: suspend () -> MetalioListOutcome,
    private val lookupBuild: suspend (elfSha256: String) -> MetalioCachedBuild?,
    private val connectedHost: suspend () -> String?,
    private val installApp: suspend (MetalioInstallRequest) -> MetalioInstallOutcome,
    private val removeApp: suspend (MetalioRemoveRequest) -> MetalioRemoveOutcome,
) {
    private val mutationMutex = Mutex()
    @Volatile
    private var mutatingDevice: Boolean = false

    public companion object {
        public const val RECONNECT_PROMPT: String =
            "请先在手机「发现 › 设备」中完成 Metalio 墨水屏局域网配对或连接；若运行原版 v2.0.89+ 固件，请在墨水屏打开「传输」页选择「WIFI 传输」或「热点传输」（192.168.4.1）并把屏幕显示的局域网 IP 发给我。"

        private val ERROR_CODES: Set<String> = setOf(
            "not_bound", "not_connected", "invalid_host", "invalid_arguments", "no_build",
            "app_not_found", "busy", "build_failed", "connect_failed", "install_failed",
            "remove_failed", "approval_denied", "permission_denied",
        )

        private val NOT_BOUND: BotMCPCallResult = BotMCPCallResult.failure(
            "not_bound",
            "这个 Bot 没有绑定 Metalio 墨水屏，不能使用 Metalio 应用工具",
        )

        private fun failure(code: String, message: String): BotMCPCallResult =
            BotMCPCallResult.failure(if (code in ERROR_CODES) code else "connect_failed", message)

        private fun failureWithReconnect(code: String, detail: String): BotMCPCallResult {
            val msg = if (detail.isEmpty()) RECONNECT_PROMPT else "$detail。$RECONNECT_PROMPT"
            return failure(code, msg)
        }

        private fun hasOnlyKeys(value: JsonValue, allowed: Set<String>): Boolean {
            val obj = value as? JsonObject ?: return false
            return obj.members.keys.all { it in allowed }
        }

        private fun stringField(obj: JsonObject, key: String): String? =
            (obj.members[key] as? JsonString)?.value

        private fun snapshotJson(snap: MetalioDeviceSnapshot): JsonObject = JsonObject(
            linkedMapOf(
                "ok" to JsonBool(true),
                "host" to JsonString(snap.host),
                "transport" to JsonString(snap.transport.wire),
                "sdMounted" to JsonBool(snap.sdMounted),
                "totalBytes" to JsonNumber(snap.totalBytes.toString()),
                "freeBytes" to JsonNumber(snap.freeBytes.toString()),
                "appsCount" to JsonNumber(snap.apps.size.toString()),
                "apps" to JsonArray(
                    snap.apps.map { app ->
                        JsonObject(
                            linkedMapOf(
                                "name" to JsonString(app.name),
                                "dir" to JsonBool(app.isDirectory),
                                "size" to JsonNumber(app.sizeBytes.toString()),
                            ),
                        )
                    },
                ),
            ),
        )
    }

    public suspend fun isBound(botId: String): Boolean {
        val key = deviceKey(botId) ?: return false
        return MetalioAppBinding.matches(key)
    }

    public suspend fun connect(arguments: JsonValue, principal: BotGatewayPrincipal): BotMCPCallResult {
        if (!isBound(principal.botId)) return NOT_BOUND
        if (!hasOnlyKeys(arguments, setOf("host"))) {
            return failure("invalid_arguments", "MetalioConnect 只接受可选的 host（局域网内网 IPv4）；配对凭据仅在手机原生界面处理，不能通过工具参数传入")
        }
        val args = arguments as JsonObject
        val hasHost = "host" in args.members

        val targetHost: String? = if (hasHost) {
            val raw = stringField(args, "host")
            raw?.let { MetalioAppBinding.normalizeTransferHost(it) }
                ?: return failureWithReconnect(
                    "invalid_host",
                    "设备地址不是合法的局域网内网 IPv4（例如 192.168.1.50 或热点 192.168.4.1；禁止公网地址与 127.0.0.1）",
                )
        } else {
            // Omitted host keeps the enrolled-session reconnect branch reachable; the transport
            // falls back to the stock hotspot only when nothing is enrolled.
            null
        }
        return when (val out = connectDevice(MetalioConnectRequest(host = targetHost))) {
            is MetalioConnectOutcome.Connected -> BotMCPCallResult.success(snapshotJson(out.snapshot))
            is MetalioConnectOutcome.Failed -> failureWithReconnect(out.code, out.message)
        }
    }

    public suspend fun build(arguments: JsonValue, principal: BotGatewayPrincipal): BotMCPCallResult {
        if (!isBound(principal.botId)) return NOT_BOUND
        if (!hasOnlyKeys(arguments, setOf("source", "iconPbm"))) {
            return failure("invalid_arguments", "MetalioAppBuild 只接受可选的 source 与 iconPbm")
        }
        val args = arguments as JsonObject
        var source: String? = null
        if ("source" in args.members) {
            val str = stringField(args, "source")
            if (str.isNullOrEmpty()) {
                return failure("invalid_arguments", "source 必须是非空字符串（省略则编译内置示例应用）")
            }
            if (str.toByteArray(Charsets.UTF_8).size > MetalioAppBinding.MAX_SOURCE_BYTES) {
                return failure("invalid_arguments", "source 超过最大长度 ${MetalioAppBinding.MAX_SOURCE_BYTES} 字节")
            }
            source = str
        }
        var iconPbm: String? = null
        if ("iconPbm" in args.members) {
            val str = stringField(args, "iconPbm")
            if (str.isNullOrEmpty() || str.toByteArray(Charsets.UTF_8).size > MetalioAppBinding.MAX_ICON_PBM_BYTES) {
                return failure("invalid_arguments", "iconPbm 必须是非空且不超过 32 KiB 的 128x128 PBM 文本")
            }
            iconPbm = str
        }
        return when (val out = buildApp(MetalioBuildRequest(source = source, iconPbm = iconPbm))) {
            is MetalioBuildOutcome.Built -> BotMCPCallResult.success(
                JsonObject(
                    linkedMapOf(
                        "ok" to JsonBool(true),
                        "target" to JsonString("esp32s31"),
                        "abiVersion" to JsonNumber("1"),
                        "elfSha256" to JsonString(out.info.elfSha256),
                        "bytes" to JsonNumber(out.info.bytes.toString()),
                        "compileMs" to JsonNumber(out.info.compileMs.toString()),
                        "linkMs" to JsonNumber(out.info.linkMs.toString()),
                        "totalMs" to JsonNumber(out.info.totalMs.toString()),
                    ),
                ),
            )
            MetalioBuildOutcome.Busy -> failure("busy", "当前已有一次编译正在进行，请稍候再试")
            is MetalioBuildOutcome.Failed -> failure("build_failed", out.message)
        }
    }

    public suspend fun list(arguments: JsonValue, principal: BotGatewayPrincipal): BotMCPCallResult {
        if (!isBound(principal.botId)) return NOT_BOUND
        if (!hasOnlyKeys(arguments, emptySet())) {
            return failure("invalid_arguments", "MetalioAppList 不接受任何参数")
        }
        return when (val out = listApps()) {
            is MetalioListOutcome.Loaded -> BotMCPCallResult.success(snapshotJson(out.snapshot))
            MetalioListOutcome.NotConnected -> failureWithReconnect("not_connected", "尚未连接到 Metalio 墨水屏")
            is MetalioListOutcome.Failed -> failureWithReconnect(out.code, out.message)
        }
    }

    public suspend fun install(
        arguments: JsonValue,
        principal: BotGatewayPrincipal,
        authority: BotTurnAuthority,
        requestApproval: suspend (BotToolEffect) -> BotApprovalOutcome,
    ): BotMCPCallResult {
        if (!isBound(principal.botId)) return NOT_BOUND
        if (!authority.isUserTurn || principal.kind == BotSessionKind.VERIFIER || principal.kind == BotSessionKind.MAINTAINER) {
            return failure("permission_denied", "无线安装应用只能在用户的普通对话回合中发起")
        }
        if (!hasOnlyKeys(arguments, setOf("elfSha256", "appId", "name", "nameEn", "version", "description"))) {
            return failure("invalid_arguments", "MetalioAppInstall 参数不合法")
        }
        val args = arguments as JsonObject
        val elfSha256 = stringField(args, "elfSha256")?.lowercase(Locale.ROOT)
        if (elfSha256 == null || !MetalioAppBinding.isValidSha256(elfSha256)) {
            return failure("invalid_arguments", "elfSha256 必须是 64 位小写十六进制（来自 MetalioAppBuild）")
        }
        val appId = stringField(args, "appId")
        if (appId == null || !MetalioAppBinding.isValidAppId(appId)) {
            return failure("invalid_arguments", "appId 必须以小写字母开头，仅含小写字母/数字/下划线/连字符，最多 48 字符")
        }
        val rawName = stringField(args, "name")
        if (rawName == null || !MetalioAppBinding.isValidAppName(rawName, MetalioAppBinding.MAX_APP_NAME_LENGTH)) {
            return failure("invalid_arguments", "name 必须是 1–40 字节合法应用名（不能含路径分隔符或非法字符）")
        }
        val name = rawName.trim()
        val rawEn = stringField(args, "nameEn")?.trim()
        val nameEn = if (!rawEn.isNullOrEmpty()) {
            if (rawEn.toByteArray(Charsets.UTF_8).size > 64) return failure("invalid_arguments", "nameEn 最多 64 字节")
            rawEn
        } else {
            appId
        }
        val rawVer = stringField(args, "version")?.trim()
        val version = if (!rawVer.isNullOrEmpty()) {
            if (!MetalioAppBinding.isValidVersion(rawVer)) return failure("invalid_arguments", "version 必须是 X.Y.Z 格式")
            rawVer
        } else {
            "1.0.0"
        }
        val rawDesc = stringField(args, "description")?.trim()
        val description = if (!rawDesc.isNullOrEmpty()) {
            if (rawDesc.toByteArray(Charsets.UTF_8).size > 240) return failure("invalid_arguments", "description 最多 240 字节")
            rawDesc
        } else {
            name
        }

        val host = connectedHost()?.takeIf { it.isNotEmpty() }
            ?: return failureWithReconnect("not_connected", "尚未连接到 Metalio 墨水屏")
        val cached = lookupBuild(elfSha256)
            ?: return failure("no_build", "未找到摘要为 ${elfSha256.take(12)} 的本地编译产物，请先调用 MetalioAppBuild")
        if (mutatingDevice) return failure("busy", "当前正在向 Metalio 墨水屏传输或删除应用，请稍候")

        val effect = MetalioAppToolEffects.installApprovalEffect(
            host = host, name = name, appId = appId, bytes = cached.bytes, elfSha256 = elfSha256,
        )
        val approval = requestApproval(effect)
        if (!approval.allowed) {
            return failure("approval_denied", approval.message ?: "用户未允许本次安装，设备 SD 卡未作任何改动")
        }

        return mutationMutex.withLock {
            mutatingDevice = true
            try {
                val req = MetalioInstallRequest(
                    elfSha256 = elfSha256, appId = appId, name = name,
                    nameEn = nameEn, version = version, description = description,
                )
                when (val out = installApp(req)) {
                    is MetalioInstallOutcome.Installed -> BotMCPCallResult.success(
                        JsonObject(
                            linkedMapOf(
                                "ok" to JsonBool(true),
                                "host" to JsonString(out.host),
                                "name" to JsonString(out.name),
                                "appId" to JsonString(out.appId),
                                "path" to JsonString("/metalio/e-ink/apps/${out.name}"),
                                "bytes" to JsonNumber(out.bytes.toString()),
                                "elapsedMs" to JsonNumber(out.elapsedMs.toString()),
                                "next" to JsonString("已安装到 /metalio/e-ink/apps/${out.name}/。退出墨水屏传输页回到首页即可看到并打开新应用。"),
                            ),
                        ),
                    )
                    MetalioInstallOutcome.NotConnected -> failureWithReconnect("not_connected", "Metalio 墨水屏连接已断开")
                    MetalioInstallOutcome.NoBuild -> failure("no_build", "本地编译产物已过期，请重新编译")
                    is MetalioInstallOutcome.Failed -> failureWithReconnect("install_failed", out.message)
                }
            } finally {
                mutatingDevice = false
            }
        }
    }

    public suspend fun remove(
        arguments: JsonValue,
        principal: BotGatewayPrincipal,
        authority: BotTurnAuthority,
        requestApproval: suspend (BotToolEffect) -> BotApprovalOutcome,
    ): BotMCPCallResult {
        if (!isBound(principal.botId)) return NOT_BOUND
        if (!authority.isUserTurn || principal.kind == BotSessionKind.VERIFIER || principal.kind == BotSessionKind.MAINTAINER) {
            return failure("permission_denied", "删除设备应用只能在用户的普通对话回合中发起")
        }
        if (!hasOnlyKeys(arguments, setOf("name"))) {
            return failure("invalid_arguments", "name 必须是合法的已安装应用目录名")
        }
        val rawName = stringField(arguments as JsonObject, "name")
        if (rawName == null || !MetalioAppBinding.isValidAppName(rawName, MetalioAppBinding.MAX_INSTALLED_NAME_LENGTH)) {
            return failure("invalid_arguments", "name 必须是合法的已安装应用目录名")
        }
        val name = rawName.trim()

        val snap = when (val out = listApps()) {
            is MetalioListOutcome.Loaded -> out.snapshot
            MetalioListOutcome.NotConnected -> return failureWithReconnect("not_connected", "尚未连接到 Metalio 墨水屏")
            is MetalioListOutcome.Failed -> return failureWithReconnect(out.code, out.message)
        }
        if (snap.apps.none { it.name == name }) {
            return failure("app_not_found", "在 /metalio/e-ink/apps 中未找到应用「$name」")
        }
        if (mutatingDevice) return failure("busy", "当前正在操作 Metalio 墨水屏，请稍候")

        val effect = MetalioAppToolEffects.removeApprovalEffect(host = snap.host, name = name)
        val approval = requestApproval(effect)
        if (!approval.allowed) {
            return failure("approval_denied", approval.message ?: "用户未允许删除，应用保持不变")
        }

        return mutationMutex.withLock {
            mutatingDevice = true
            try {
                when (val out = removeApp(MetalioRemoveRequest(name))) {
                    is MetalioRemoveOutcome.Removed -> BotMCPCallResult.success(
                        JsonObject(
                            linkedMapOf(
                                "ok" to JsonBool(true),
                                "host" to JsonString(out.host),
                                "name" to JsonString(out.name),
                                "deletedCount" to JsonNumber(out.deletedCount.toString()),
                            ),
                        ),
                    )
                    MetalioRemoveOutcome.NotConnected -> failureWithReconnect("not_connected", "Metalio 墨水屏连接已断开")
                    is MetalioRemoveOutcome.Failed -> failureWithReconnect("remove_failed", out.message)
                }
            } finally {
                mutatingDevice = false
            }
        }
    }
}
