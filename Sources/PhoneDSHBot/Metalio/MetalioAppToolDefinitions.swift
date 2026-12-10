// SPDX-License-Identifier: MIT

import Foundation

/// Tool definitions of `metalio-elf-app-v1` (spec/device/v1/metalio-elf-app.md §4).
/// Names, descriptions and input schemas are frozen in the `metalioElfApp` section
/// of `spec/bot/v1/golden/tool-catalog.phone.json`.
public enum MetalioAppToolDefinitions {
    public static let connect = BotMCPToolDefinition(
        name: MetalioAppToolNames.connect,
        description: "Connect this phone to a Metalio E-Ink 4 Plus over stock v2.0.89+ Wi-Fi/hotspot file transfer or reconnect an already-enrolled session. Pass host (private LAN IPv4 such as 192.168.1.50 or http://192.168.4.1/); omit host to reconnect the enrolled session, falling back to the stock hotspot 192.168.4.1 only when no session is enrolled. Returns SD card storage and installed ELF apps.",
        inputSchema: .object([
            "type": .string("object"),
            "properties": .object([
                "host": .object(["type": .string("string"), "minLength": .number(1)]),
            ]),
            "additionalProperties": .bool(false),
        ])
    )

    public static let build = BotMCPToolDefinition(
        name: MetalioAppToolNames.build,
        description: "Compile and link a freestanding C ELF app (int app_main(int argc, char** argv) against app_api.h ABI 1) for Metalio E-Ink 4 Plus (ESP32-S31, RISC-V ilp32f) locally on this phone in a few seconds. Pass source (complete C source) or omit source to build the starter demo app. Validates imported symbols against app_runtime_math.def and embeds a 128x128 XZIC icon. Returns elfSha256 and bytes for MetalioAppInstall.",
        inputSchema: .object([
            "type": .string("object"),
            "properties": .object([
                "source": .object([
                    "type": .string("string"),
                    "minLength": .number(1),
                    "maxLength": .number(Double(MetalioAppBinding.maxSourceBytes)),
                ]),
                "iconPbm": .object([
                    "type": .string("string"),
                    "minLength": .number(1),
                    "maxLength": .number(Double(MetalioAppBinding.maxIconPbmBytes)),
                ]),
            ]),
            "additionalProperties": .bool(false),
        ])
    )

    public static let list = BotMCPToolDefinition(
        name: MetalioAppToolNames.list,
        description: "List ELF apps currently installed in /metalio/e-ink/apps on the connected Metalio E-Ink 4 Plus along with SD card free/total storage.",
        inputSchema: .object([
            "type": .string("object"),
            "properties": .object([:]),
            "additionalProperties": .bool(false),
        ])
    )

    public static let install = BotMCPToolDefinition(
        name: MetalioAppToolNames.install,
        description: "Wirelessly install an ELF app compiled earlier in this app session onto the connected Metalio E-Ink 4 Plus (stock v2.0.89+) over Wi-Fi / AP file transfer into /metalio/e-ink/apps/<name>/. Pass elfSha256 from MetalioAppBuild, appId (lowercase slug), and name (1-40 chars). Always asks the user to confirm on the phone first.",
        inputSchema: .object([
            "type": .string("object"),
            "required": .array([.string("elfSha256"), .string("appId"), .string("name")]),
            "properties": .object([
                "elfSha256": .object(["type": .string("string"), "pattern": .string("^[0-9a-f]{64}$")]),
                "appId": .object(["type": .string("string"), "pattern": .string("^[a-z][a-z0-9_-]{0,47}$")]),
                "name": .object([
                    "type": .string("string"),
                    "minLength": .number(1),
                    "maxLength": .number(Double(MetalioAppBinding.maxAppNameLength)),
                ]),
                "nameEn": .object(["type": .string("string"), "minLength": .number(1), "maxLength": .number(64)]),
                "version": .object(["type": .string("string"), "pattern": .string("^[0-9]+\\.[0-9]+\\.[0-9]+$")]),
                "description": .object(["type": .string("string"), "minLength": .number(1), "maxLength": .number(240)]),
            ]),
            "additionalProperties": .bool(false),
        ])
    )

    public static let remove = BotMCPToolDefinition(
        name: MetalioAppToolNames.remove,
        description: "Delete an installed ELF app directory from /metalio/e-ink/apps/<name> on the connected Metalio E-Ink 4 Plus over Wi-Fi / AP file transfer. Pass name from MetalioAppList. Always asks the user to confirm on the phone first.",
        inputSchema: .object([
            "type": .string("object"),
            "required": .array([.string("name")]),
            "properties": .object([
                "name": .object([
                    "type": .string("string"),
                    "minLength": .number(1),
                    "maxLength": .number(Double(MetalioAppBinding.maxInstalledNameLength)),
                ]),
            ]),
            "additionalProperties": .bool(false),
        ])
    )

    public static let all: [BotMCPToolDefinition] = [connect, build, list, install, remove]
}

/// Effect classifications frozen in `spec/bot/v1/golden/tool-effects.phone.json`.
public enum MetalioAppToolEffects {
    public static let connectOperation = "device.metalio.connect"
    public static let buildOperation = "device.metalio.build"
    public static let listOperation = "device.metalio.list"
    public static let installOperation = "device.metalio.install"
    public static let removeOperation = "device.metalio.remove"

    public static func connectEffect(host: String, isMcp: Bool = false) -> BotToolEffect {
        let normalized = MetalioAppBinding.normalizeTransferHost(host) ?? ""
        let resource = normalized.isEmpty ? "metalio:connect" : "metalio:connect&host=\(normalized)"
        return BotToolEffect(
            tool: MetalioAppToolNames.connect, operation: connectOperation,
            resource: resource, target: resource, mutability: .write, policy: .auto,
            label: "连接 Metalio 墨水屏",
            detail: "通过局域网 Wi-Fi 或设备热点连接 Metalio E-Ink 4 Plus 网页传输服务。",
            known: true, isMcp: isMcp)
    }

    public static func buildEffect(isMcp: Bool = false) -> BotToolEffect {
        BotToolEffect(
            tool: MetalioAppToolNames.build, operation: buildOperation,
            resource: "metalio:build", target: "metalio:build", mutability: .read, policy: .auto,
            label: "编译 Metalio 墨水屏应用",
            detail: "在手机本地离线编译 ESP32-S31 RISC-V ilp32f ELF 应用，不向设备发送任何内容。",
            known: true, isMcp: isMcp)
    }

    public static func listEffect(isMcp: Bool = false) -> BotToolEffect {
        BotToolEffect(
            tool: MetalioAppToolNames.list, operation: listOperation,
            resource: "metalio:list", target: "metalio:list", mutability: .read, policy: .auto,
            label: "查看 Metalio 已装应用",
            detail: "只读取 Metalio 墨水屏 SD 卡空间与 /metalio/e-ink/apps 中的已安装应用。",
            known: true, isMcp: isMcp)
    }

    public static func classifierInstallEffect(elfSha256: String, isMcp: Bool = false) -> BotToolEffect {
        let digest = elfSha256.lowercased()
        let resource = MetalioAppBinding.isValidSha256(digest) ? "metalio:install&elf=\(digest)" : "metalio:install"
        return BotToolEffect(
            tool: MetalioAppToolNames.install, operation: installOperation,
            resource: resource, target: resource, mutability: .destructive, policy: .ask,
            label: "无线安装应用到 Metalio 墨水屏",
            detail: "通过 Wi-Fi / 热点网页传输将本次编译的 ELF 应用写入 Metalio SD 卡；每次安装都需要你确认。",
            known: true, isMcp: isMcp)
    }

    public static func classifierRemoveEffect(name: String, isMcp: Bool = false) -> BotToolEffect {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let resource = trimmed.isEmpty ? "metalio:remove" : "metalio:remove&name=\(trimmed)"
        return BotToolEffect(
            tool: MetalioAppToolNames.remove, operation: removeOperation,
            resource: resource, target: resource, mutability: .destructive, policy: .ask,
            label: "删除 Metalio 墨水屏应用",
            detail: "通过 Wi-Fi / 热点网页传输删除 Metalio SD 卡上的指定应用目录；删除后无法恢复，每次删除都需要你确认。",
            known: true, isMcp: isMcp)
    }

    public static func installApprovalEffect(host: String, name: String, appId: String,
                                             bytes: Int, elfSha256: String) -> BotToolEffect {
        let resource = "metalio:install&elf=\(elfSha256)"
        let shortDigest = String(elfSha256.prefix(12))
        let kb = max(1, (bytes + 1023) / 1024)
        return BotToolEffect(
            tool: MetalioAppToolNames.install, operation: installOperation,
            resource: resource, target: resource, mutability: .destructive, policy: .ask,
            label: "无线安装应用到 Metalio 墨水屏",
            detail: "即将把应用「\(name)」（\(appId)，\(kb) KB，ELF 摘要 \(shortDigest)）通过 Wi-Fi 安装到 Metalio 墨水屏（\(host)）的 SD 卡。每次安装都需要你确认。",
            known: true, isMcp: false)
    }

    public static func removeApprovalEffect(host: String, name: String) -> BotToolEffect {
        let resource = "metalio:remove&name=\(name)"
        return BotToolEffect(
            tool: MetalioAppToolNames.remove, operation: removeOperation,
            resource: resource, target: resource, mutability: .destructive, policy: .ask,
            label: "删除 Metalio 墨水屏应用",
            detail: "即将从 Metalio 墨水屏（\(host)）SD 卡删除应用「\(name)」（/metalio/e-ink/apps/\(name)）。删除后无法恢复。",
            known: true, isMcp: false)
    }
}
