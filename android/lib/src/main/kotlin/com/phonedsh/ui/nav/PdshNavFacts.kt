// The host's read-only snapshot of every routed page, plus the write handoffs.
// SPDX-License-Identifier: MIT
//
// Spec: `spec/ui/v1/README.md` §3.1 rule 3 — a page with no harness event anchor
// takes the host's read-only snapshot as its UiState-side input, and the page
// itself never reads the clock, the network or the engine. This file is that
// snapshot: one field per page, every field defaulting to "not reported".
//
// The default value of each field is the honest one for a host that cannot read
// it. `null` or an empty facts object makes the page render its 未知 / EMPTY
// state; it never becomes `0`, `emptyList()` or a fabricated success. A host
// fills a field only from a measurement it actually made.
//
// [PdshHostAction] is the other direction. This file only names the gestures; a
// host performs the ones it owns and answers the rest with that fact. The Android
// host, for instance, performs the engine stop/start, the Web-surface retry and
// the model-service save (into its own device store), and says so on the routes
// whose writes it cannot perform. A page is never told a write succeeded: the
// facts only change when a real read reports a new value.
package com.phonedsh.ui.nav

import androidx.compose.runtime.Immutable
import com.phonedsh.ui.page.AutomationFacts
import com.phonedsh.ui.page.AutomationScheduleDraft
import com.phonedsh.ui.page.BackgroundFacts
import com.phonedsh.ui.page.BusyEnterMode
import com.phonedsh.ui.page.ConfigurationFacts
import com.phonedsh.ui.page.EgressAllowListFacts
import com.phonedsh.ui.page.ExportFacts
import com.phonedsh.ui.page.MCPEditorFacts
import com.phonedsh.ui.page.MCPRegistryFacts
import com.phonedsh.ui.page.MCPServerDraft
import com.phonedsh.ui.page.ModelProviderFacts
import com.phonedsh.ui.page.ModelServiceKind
import com.phonedsh.ui.page.VoiceServiceFacts
import com.phonedsh.ui.page.PermissionTier
import com.phonedsh.ui.page.PhonePermissionsFacts
import com.phonedsh.ui.page.ProviderDraft
import com.phonedsh.ui.page.RuntimeFacts
import com.phonedsh.ui.page.SettingsFacts
import com.phonedsh.ui.page.ShellSnapshot
import com.phonedsh.ui.page.WebSearchFacts
import com.phonedsh.ui.page.WebSearchMode
import com.phonedsh.ui.page.WebSurfaceFacts
import com.phonedsh.ui.page.WorkbenchSnapshot
import com.phonedsh.ui.page.WorkspaceFoldersSnapshot

/**
 * One gesture a settings page made that this host cannot persist.
 *
 * The mirrored settings index (`spec/ui/v1/README.md` §1 `SettingsPage`) owns three
 * write gestures: the 后台运行 switch, the 发送消息时 menu and the 新会话默认权限
 * preset. This host implements no settings write, so the router hands each one
 * back through [PdshNavHost]'s `onSettingsWrite` seam instead of pretending the
 * facts changed. Every write is token-free: a boolean, a mode id or a preset.
 */
public sealed interface SettingsWrite {
    /** The stable, token-free label a host may log. */
    public val wire: String

    /** 后台运行: keep running while the screen is locked or the app is in the background. */
    public data class BackgroundKeepAlive(public val value: Boolean) : SettingsWrite {
        override val wire: String = "settings.background"
    }

    /** 发送消息时: queue the message or steer the running task. */
    public data class BusyEnter(public val mode: BusyEnterMode) : SettingsWrite {
        override val wire: String = "settings.busy-enter"
    }

    /** 新会话默认权限: the preset new sessions start with. */
    public data class DefaultPermissionTier(public val tier: PermissionTier) : SettingsWrite {
        override val wire: String = "settings.permission-tier"
    }
}

/**
 * Every page's read-only input, in one value.
 *
 * @param workspaceFolders the folder list; the default reports no list (未知).
 * @param workbench the current turn's tool output; the default reports nothing.
 * @param modelProvider the configured services; the default reports no read.
 * @param webSearch the search switch and backends; the default is all 未知.
 * @param mcp the MCP registry; the default reports no list.
 * @param mcpEditor the stored server the editor opens on; the default is a new
 *   server form (nothing is stored).
 * @param lan LAN MCP device discovery; the default host has none, so 扫描局域网设备
 *   renders disabled with the page's own "not wired" line.
 * @param runtime the engine/runtime snapshot; the default reports no read.
 * @param egress the effective allow list; the default reports no list.
 * @param automation the schedules; the default reports no list.
 * @param configuration the session/plugin configuration; no read by default.
 * @param webSurface the engine/WebView/page facts; no read by default.
 * @param settings the mirrored settings index's row values, one field per row,
 *   including the platform appendix.
 * @param shell the command surface the host really carries: the accelerators it
 *   advertises, their read-only limits and the run being shown. The default is
 *   the empty snapshot, which the page renders as 还没接上命令 — never as "no
 *   commands exist".
 * @param phonePermissions the phone-capability matrix's read-only input: what this
 *   host read about its own permissions, and the use audit it has (or has not). The
 *   default reports no read at all, so a host that never wired the matrix renders
 *   未知 on every row instead of borrowing a status.
 * @param background 后台保活的诊断读数. It was missing until the L55 lane wired
 *   `BackgroundPage`: without a field the page could only be handed
 *   `BackgroundFacts()` inline, which made "the host never reads this" and "this
 *   router does not accept the read" look the same. The default still reports no
 *   snapshot — an unread host renders 未知, never 0 seconds.
 */
@Immutable
public data class PdshNavFacts(
    public val workspaceFolders: WorkspaceFoldersSnapshot = WorkspaceFoldersSnapshot(),
    public val workbench: WorkbenchSnapshot = WorkbenchSnapshot(),
    public val modelProvider: ModelProviderFacts = ModelProviderFacts(),
    /** 模型服务 › 语音识别 / 语音合成: the user's own ASR and TTS services. */
    public val voiceServices: VoiceServiceFacts = VoiceServiceFacts(),
    public val webSearch: WebSearchFacts = WebSearchFacts(),
    public val mcp: MCPRegistryFacts = MCPRegistryFacts(),
    public val mcpEditor: MCPEditorFacts = MCPEditorFacts(),
    public val lan: com.phonedsh.ui.page.LanDiscoveryFacts = com.phonedsh.ui.page.LanDiscoveryFacts(),
    public val bluetooth: com.phonedsh.ui.page.BluetoothFacts = com.phonedsh.ui.page.BluetoothFacts(),
    public val ssh: com.phonedsh.ui.page.SSHFacts = com.phonedsh.ui.page.SSHFacts(),
    /** Android ADB: the saved target and the last 保存 / 测试连接 status (host-owned). */
    public val androidAdb: com.phonedsh.ui.page.AndroidAdbFacts = com.phonedsh.ui.page.AndroidAdbFacts(),
    /** Tono 账号: the session facts (phone hint, re-verification date), host-owned. */
    public val tonoAccount: com.phonedsh.ui.page.TonoAccountFacts = com.phonedsh.ui.page.TonoAccountFacts(),
    /** 发现 › Gmail: the account, the results and the open message, host-owned. */
    public val gmail: com.phonedsh.ui.page.GmailConnectorFacts = com.phonedsh.ui.page.GmailConnectorFacts(),
    /** 发现 › GitHub: the connection and the authorized repositories, host-owned. */
    public val github: com.phonedsh.ui.page.GitHubConnectorFacts = com.phonedsh.ui.page.GitHubConnectorFacts(),
    /** 发现 › 邮箱: the connected mailboxes and the add form's state, host-owned. */
    public val mail: com.phonedsh.ui.page.MailConnectorFacts = com.phonedsh.ui.page.MailConnectorFacts(),
    /** 发现 › 腾讯文档: the OAuth connection state, host-owned. */
    public val tencentDocs: com.phonedsh.ui.page.McpConnectorFacts = com.phonedsh.ui.page.McpConnectorFacts(),
    public val runtime: RuntimeFacts = RuntimeFacts(),
    public val egress: EgressAllowListFacts = EgressAllowListFacts(),
    public val automation: AutomationFacts = AutomationFacts(),
    public val configuration: ConfigurationFacts = ConfigurationFacts(),
    public val webSurface: WebSurfaceFacts = WebSurfaceFacts(),
    public val settings: SettingsFacts = SettingsFacts(),
    public val shell: ShellSnapshot = ShellSnapshot(),
    public val phonePermissions: PhonePermissionsFacts = PhonePermissionsFacts(),
    public val background: BackgroundFacts = BackgroundFacts(),
    /** Per-operation host availability; omitted actions remain unavailable. */
    public val actionAvailability: PdshActionAvailabilities = PdshActionAvailabilities(),
    /** Current chat/session identity; null means the host has not read it. */
    public val sessionIdentity: PdshSessionIdentity? = null,
    /** Session list; null means unread, while an empty list means read and empty. */
    public val sessions: List<PdshSessionRecord>? = null,
    /** Workspace target, preserving the 手机工作区 default, explicit unassigned, and unknown. */
    public val workspaceSelection: PdshWorkspaceSelection? = null,
    /** Device and connection facts; null means the host supplied no device read. */
    public val device: PdshDeviceFacts? = null,
    /** Permission summary; null means the host did not measure it. */
    public val permissionSummary: PdshPermissionSummary? = null,
    /** Artifact catalog; null means unread, empty means read with no artifacts. */
    public val artifacts: List<PdshArtifactFact>? = null,
    /** Durable context-loss fact; null means none was reported to this snapshot. */
    public val contextLost: PdshContextLostFact? = null,
    /** License catalog; null means the host has not read or does not expose one. */
    public val licenses: List<PdshLicenseFact>? = null,
    /** Request-bound provider result receipts; null means no result read was supplied. */
    public val providerOperations: List<PdshProviderOperationFact>? = null,
    /** Archived-session scan state; unknown is distinct from an empty archive. */
    public val sessionsWaiting: Boolean = true,
    /** Host-reported session scan failure, if present. */
    public val sessionsFailure: String? = null,
    /** Diagnostics export report snapshot; empty by default until the host writes one. */
    public val export: ExportFacts = ExportFacts(),
)

/** Session identity facts kept distinct from route and local draft state. */
public data class PdshSessionIdentity(
    /** Host session id; null when a current session is not known. */
    public val sessionId: String?,
    /** Host-reported title; null when unread or untitled. */
    public val title: String?,
    /** Host-reported workspace id; null when unassigned or unknown. */
    public val workspaceId: String?,
)

/** One host-read session row, including archive status. */
public data class PdshSessionRecord(
    /** Stable session id from the host. */
    public val id: String,
    /** Host-reported title; null remains unknown. */
    public val title: String?,
    /** Host-reported archive state; null remains unknown. */
    public val archived: Boolean?,
    /** Host-reported workspace id; null remains unassigned or unknown. */
    public val workspaceId: String?,
    /** Host-reported update timestamp; null means it was not measured. */
    public val updatedAt: String?,
)

/** Workspace selection without conflating default, unassigned, and unread. */
public sealed interface PdshWorkspaceSelection {
    /** The host selected its built-in 手机工作区 / Phone Workspace default group. */
    public data object DailyDefault : PdshWorkspaceSelection
    /** The host selected this identified workspace. */
    public data class Assigned(public val workspaceId: String) : PdshWorkspaceSelection
    /** The host explicitly reported no workspace assignment. */
    public data object Unassigned : PdshWorkspaceSelection
    /** The host did not report a selection. */
    public data object Unknown : PdshWorkspaceSelection
}

/** Device facts retain unknown collection and capability states. */
public data class PdshDeviceFacts(
    /** Host-read devices; null means catalog unread and empty means none found. */
    public val devices: List<PdshDeviceRecord>?,
    /** Whether this host can connect; null means unknown. */
    public val canConnect: Boolean?,
)

/** One device row returned by a host read. */
public data class PdshDeviceRecord(
    /** Stable host/device identity. */
    public val id: String,
    /** Host-reported display name; null remains unknown. */
    public val name: String?,
    /** Host-reported connected state; null remains unknown. */
    public val connected: Boolean?,
)

/** Compact permission read without inferred grants. */
public data class PdshPermissionSummary(
    /** Permissions measured by the host; null means unread. */
    public val permissions: Map<String, Boolean>?,
    /** Host-reported read failure, if any. */
    public val failure: String?,
)

/** Host-reported artifact facts preserve attribution uncertainty. */
public data class PdshArtifactFact(
    /** Stable artifact id. */
    public val id: String,
    /** Host-reported display name; null remains unknown. */
    public val name: String?,
    /** Original resource URI when the host read one. */
    public val originalUri: String?,
    /** Session attribution; null means the host did not establish one. */
    public val sessionId: String?,
)

/** Durable context-loss report associated with the request and session that produced it. */
public data class PdshContextLostFact(
    /** Correlation id of the operation that reported the loss. */
    public val requestId: String,
    /** Session whose context was lost. */
    public val sessionId: String,
    /** Host-reported explanation. */
    public val reason: String,
)

/** One license row read from the host's actual catalog. */
public data class PdshLicenseFact(
    /** Stable catalog identity. */
    public val id: String,
    /** Host-reported display name. */
    public val name: String?,
    /** Host-reported license text or URI, if available. */
    public val source: String?,
)

/**
 * One gesture this host cannot complete itself, handed to the composition root.
 *
 * Every action's [wire] label is token-free, and a host logs only that label: no
 * log line quotes a prompt, a credential, a URL or a command line. A payload may
 * still carry what the person just typed (a draft's key, a shell argument) —
 * that is the gesture's data, handed to the host once, never a fact the page
 * reads back.
 */
public sealed interface PdshHostAction {
    /** The stable, token-free label a host may log. */
    public val wire: String

    /** Create a workspace folder from the typed name (not logged). */
    public data class WorkspaceCreate(public val name: String) : PdshHostAction {
        override val wire: String = "workspace.create"
    }

    /** Make a folder current. */
    public data class WorkspaceSwitch(public val id: String) : PdshHostAction {
        override val wire: String = "workspace.switch"
    }

    /** Delete a folder after its confirmation. */
    public data class WorkspaceDelete(public val id: String) : PdshHostAction {
        override val wire: String = "workspace.delete"
    }

    /** A folder row asked for its file listing (the files page). */
    public data class OpenWorkspaceFiles(public val id: String) : PdshHostAction {
        override val wire: String = "workspace.files"
    }

    /** Re-read the folder list. */
    public data object RefreshWorkspace : PdshHostAction {
        override val wire: String = "workspace.refresh"
    }

    /** Re-read the schedules. */
    public data object RefreshAutomation : PdshHostAction {
        override val wire: String = "automation.refresh"
    }

    /** Ask for older delivery rows. */
    public data object LoadMoreAutomationHistory : PdshHostAction {
        override val wire: String = "automation.history.more"
    }

    /** Read one schedule's history page, carrying its opaque cursor when present. */
    public data class LoadAutomationHistory(
        public val id: String,
        public val before: String? = null,
    ) : PdshHostAction {
        override val wire: String = "automation.history"
    }

    /** Open the host's schedule editor; `null` means a new schedule. */
    public data class OpenAutomationEditor(public val id: String?) : PdshHostAction {
        override val wire: String = "automation.editor"
    }

    /** Save one validated schedule draft; the host reports a reread receipt. */
    public data class SaveAutomationSchedule(
        public val draft: AutomationScheduleDraft,
        public val submissionID: String,
    ) : PdshHostAction {
        override val wire: String = "automation.save"
    }

    /** Delete one schedule after the confirmation the page displayed. */
    public data class DeleteAutomationSchedule(public val id: String) : PdshHostAction {
        override val wire: String = "automation.delete"
    }

    /** Re-read the session configuration. */
    public data object RefreshConfiguration : PdshHostAction {
        override val wire: String = "configuration.refresh"
    }

    /** Save one staged namespace patch with the host's revision CAS. */
    public data class SaveConfigurationGroup(
        public val namespace: String,
        public val patch: Map<String, String>,
        public val requestId: String = "",
    ) : PdshHostAction {
        override val wire: String = "configuration.save"
    }

    /** Reset one overridden field to the DSH default. */
    public data class ResetConfigurationField(
        public val namespace: String,
        public val field: String,
        public val requestId: String = "",
    ) : PdshHostAction {
        override val wire: String = "configuration.reset"
    }

    /** Save the new-session permission preset with the permission CAS. */
    public data class SaveDefaultPermission(
        public val modeId: String,
        public val requestId: String = "",
    ) : PdshHostAction {
        override val wire: String = "configuration.permission"
    }

    /** Open the model-service editor; `null` means a new service. */
    public data class OpenProviderEditor(public val id: String?) : PdshHostAction {
        override val wire: String = "provider.editor"
    }

    /** Re-read the model-service list. */
    public data object RefreshModelProvider : PdshHostAction {
        override val wire: String = "provider.refresh"
    }

    /**
     * Persist one model-service draft that the person finished editing.
     *
     * The draft is the page's own view state, so it may carry the key the person
     * just typed. [wire] never does, and no host logs a payload: the host hands
     * the key to its device store and keeps nothing else. A host that cannot
     * persist the draft reports that instead of moving the facts.
     */
    public data class SaveProvider(
        public val draft: ProviderDraft,
        /** Non-secret UI correlation id; never included in the action wire/log. */
        public val requestId: String = "",
    ) : PdshHostAction {
        override val wire: String = "provider.save"
    }

    /** Persist the removal of one service, by id. */
    public data class DeleteProvider(public val id: String) : PdshHostAction {
        override val wire: String = "provider.delete"
    }

    /** Make one stored service the default for the next host start. */
    public data class SelectProvider(public val id: String) : PdshHostAction {
        override val wire: String = "provider.select"
    }

    /** Read the real `/models` catalog for one draft, bound to this request id. */
    public data class GetProviderModels(
        public val draft: ProviderDraft,
        public val requestId: String = "",
    ) : PdshHostAction {
        override val wire: String = "provider.models"
    }

    /**
     * Drop the approval this session already gave the local Ubuntu environment.
     *
     * Design §3 promises the person can revoke "at any time within this session";
     * until this action existed the only way was to stop the whole local engine,
     * which ends the session the approval belonged to. The host clears its gate
     * for the current session and the next `ubuntu run` asks again. A host that
     * granted nothing answers that nothing was revoked rather than claiming a
     * change it did not make.
     */
    public data object RevokeUbuntuApproval : PdshHostAction {
        override val wire: String = "ubuntu.approval.revoke"
    }

    /**
     * Ask the host to test one draft against its endpoint.
     *
     * A host with no test command answers with that fact; the page never claims a
     * test ran.
     */
    /** Save 语音识别 (meeting transcription). [apiKey] null keeps the stored key. Not a data class: no key in toString. */
    public class SaveVoiceAsr(
        public val baseUrl: String,
        public val model: String,
        public val language: String,
        public val apiKey: String?,
        public val clearKey: Boolean,
    ) : PdshHostAction {
        override val wire: String = "voice.asr.save"
    }

    /** Save 语音合成: Tono cloud or the user's OpenAI-compatible endpoint. */
    public class SaveVoiceTts(
        public val custom: Boolean,
        public val baseUrl: String,
        public val model: String,
        public val voice: String,
        public val apiKey: String?,
        public val clearKey: Boolean,
    ) : PdshHostAction {
        override val wire: String = "voice.tts.save"
    }

    /** Probe an ASR (`GET /models`) or TTS (`POST /audio/speech`) endpoint; [apiKey] null uses the stored key. */
    public class TestVoiceService(
        public val kind: ModelServiceKind,
        public val baseUrl: String,
        public val model: String,
        public val voice: String,
        public val apiKey: String?,
    ) : PdshHostAction {
        override val wire: String = "voice.test"
    }

    /** Save UI 操作 (UI-Venus vision model for Android accessibility screen control). [apiKey] null keeps stored key. */
    public class SaveUiOperation(
        public val baseUrl: String,
        public val model: String,
        public val apiKey: String?,
        public val clearKey: Boolean,
    ) : PdshHostAction {
        override val wire: String = "vision.ui.save"
        override fun toString(): String = "SaveUiOperation(redacted)"
    }

    /** Probe UI 操作 (`GET /models`) endpoint; saves valid settings first. */
    public class TestUiOperation(
        public val baseUrl: String,
        public val model: String,
        public val apiKey: String?,
    ) : PdshHostAction {
        override val wire: String = "vision.ui.test"
        override fun toString(): String = "TestUiOperation(redacted)"
    }

    /** Open Android System Accessibility settings so the user can enable XiaoZhi Bot screen control. */
    public data object OpenAccessibilitySettings : PdshHostAction {
        override val wire: String = "vision.ui.openAccessibility"
    }

    /** Open Android system Bluetooth or app permission settings from inline 蓝牙外设 guide. */
    public data object OpenBluetoothSettings : PdshHostAction {
        override val wire: String = "bluetooth.openSettings"
    }

    /** Refresh persisted UI 操作 config and live AccessibilityService status. */
    public data object RefreshUiOperation : PdshHostAction {
        override val wire: String = "vision.ui.refresh"
    }

    public data class TestProvider(public val draft: ProviderDraft) : PdshHostAction {
        override val wire: String = "provider.test"
    }

    /** Re-read the web-search configuration. */
    public data object RefreshWebSearch : PdshHostAction {
        override val wire: String = "websearch.refresh"
    }

    /** Re-read the MCP registry. */
    public data object RefreshMcp : PdshHostAction {
        override val wire: String = "mcp.refresh"
    }

    /**
     * 保存 one SSH connection. The draft may carry a freshly typed secret, so
     * this action is not a data class and [toString] never prints it.
     */
    public class SshSaveConnection(
        public val requestId: String,
        public val draft: com.phonedsh.ui.page.SSHConnectionDraft,
    ) : PdshHostAction {
        override val wire: String = "ssh.save"

        override fun toString(): String = "SshSaveConnection(redacted)"
    }

    /** 删除连接: the profile and its Keystore credential. */
    public data class SshDeleteConnection(public val requestId: String, public val id: String) : PdshHostAction {
        override val wire: String = "ssh.delete"
    }

    /** 读取并核对指纹: observe the server key for (host, port); nothing is trusted yet. */
    public data class SshInspectHostKey(
        public val requestId: String,
        public val host: String,
        public val port: Int,
    ) : PdshHostAction {
        override val wire: String = "ssh.inspect"
    }

    /**
     * 扫描局域网设备 (`true`) / 停止扫描 (`false`): an explicit, user-started LAN MCP
     * discovery (`spec/device/v1/lan-mcp.md`). It never connects or grants.
     */
    public data class LanScan(public val start: Boolean) : PdshHostAction {
        override val wire: String = "lan.scan"
    }

    /** 蓝牙设备 page shown (`true`) or disposed (`false`); disposal stops scan and connections. */
    public data class BluetoothPageVisible(public val visible: Boolean) : PdshHostAction {
        override val wire: String = "bluetooth.page"
    }

    /** 扫描附近 BLE 设备 / 停止扫描. */
    public data class BluetoothScan(public val start: Boolean) : PdshHostAction {
        override val wire: String = "bluetooth.scan"
    }

    /** 连接并发现设备能力 for one scan candidate (opaque id, never an address). */
    public data class BluetoothConnect(public val id: String) : PdshHostAction {
        override val wire: String = "bluetooth.connect"
    }

    /** 断开连接. */
    public data class BluetoothDisconnect(public val id: String) : PdshHostAction {
        override val wire: String = "bluetooth.disconnect"
    }

    /** The per-connection read / alert grant toggles; `null` leaves that grant as is. */
    public data class BluetoothGrant(
        public val id: String,
        public val read: Boolean? = null,
        public val alert: Boolean? = null,
    ) : PdshHostAction {
        override val wire: String = "bluetooth.grant"
    }

    /** 读取 <profile>: one standard characteristic read. */
    public data class BluetoothRead(public val id: String, public val profile: String) : PdshHostAction {
        override val wire: String = "bluetooth.read"
    }

    /** Immediate Alert level 0–2 (write without response, unconfirmed). */
    public data class BluetoothAlert(public val id: String, public val level: Int) : PdshHostAction {
        override val wire: String = "bluetooth.alert"
    }

    /** Android ADB 保存: validate and persist the drafted target (refused while an operation runs). */
    public data class AndroidAdbSave(public val draft: com.phonedsh.ui.page.AndroidAdbDraft) : PdshHostAction {
        override val wire: String = "androidAdb.save"
    }

    /** Android ADB 测试连接 with the drafted target; serialized with the android_* tools. */
    public data class AndroidAdbCheck(public val draft: com.phonedsh.ui.page.AndroidAdbDraft) : PdshHostAction {
        override val wire: String = "androidAdb.check"
    }

    /** 停止当前 Android 操作: cancel the running tool call or connection check. */
    public data object AndroidAdbCancel : PdshHostAction {
        override val wire: String = "androidAdb.cancel"
    }

    /**
     * 扫描局域网: one foreground TV scan over this phone's current Wi-Fi subnet.
     *
     * The host owns the bounds (ports, concurrency, 8 s budget) and fills
     * `AndroidAdbFacts.candidates` only with ports that actually answered.
     */
    public data object AndroidAdbScan : PdshHostAction {
        override val wire: String = "androidAdb.scan"
    }

    /**
     * 连接 one discovered candidate: save its host/port through the existing ADB
     * target flow, retrying the authorization check until the host's 90 s
     * deadline. The candidate is the page's snapshot; the host validates it.
     */
    public data class AndroidAdbConnect(
        public val candidate: com.phonedsh.ui.page.AndroidAdbCandidate,
    ) : PdshHostAction {
        override val wire: String = "androidAdb.connect"
    }

    /** 取消 one candidate's connection attempt; a cancelled attempt is never reported as success. */
    public data object AndroidAdbCancelConnect : PdshHostAction {
        override val wire: String = "androidAdb.cancelconnect"
    }

    /** One tap on the Gmail page; the search draft is hidden by the action's `toString`. */
    public data class GmailConnector(public val action: com.phonedsh.ui.page.GmailConnectorAction) : PdshHostAction {
        override val wire: String = "gmail.connector"
    }

    /** One tap on the GitHub page. */
    public data class GitHubConnector(public val action: com.phonedsh.ui.page.GitHubConnectorAction) : PdshHostAction {
        override val wire: String = "github.connector"
    }

    /** One tap on a mailbox page; `toString` of an add hides the code. */
    public data class MailConnector(public val action: com.phonedsh.ui.page.MailConnectorAction) : PdshHostAction {
        override val wire: String = "mail.connector"
    }

    /** One tap on the 腾讯文档 page. */
    public data class TencentDocsConnector(public val action: com.phonedsh.ui.page.McpConnectorAction) : PdshHostAction {
        override val wire: String = "tencentDocs.connector"
    }

    /** Tono 账号 获取验证码 for the drafted number; `toString` hides it. */
    public class TonoAccountRequestCode(public val phone: String) : PdshHostAction {
        override val wire: String = "tonoAccount.requestCode"
        override fun toString(): String = "TonoAccountRequestCode(***)"
    }

    /** Tono 账号 登录 with the drafted code; `toString` hides it. */
    public class TonoAccountSignIn(public val code: String) : PdshHostAction {
        override val wire: String = "tonoAccount.signIn"
        override fun toString(): String = "TonoAccountSignIn(***)"
    }

    /** Tono 账号 退出登录: local state first, then a best-effort logout. */
    public data object TonoAccountSignOut : PdshHostAction {
        override val wire: String = "tonoAccount.signOut"
    }

    /** Tono 账号 → 积分 → 领取积分 (spec/v1/tono-account.md §10); idempotent at the cloud. */
    public data object TonoAccountClaimCredits : PdshHostAction {
        override val wire: String = "tonoAccount.claimCredits"
    }

    /** 账户与用量 › 明细: read wallet changes and usage again (`more` = older records). */
    public data class TonoAccountLoadActivity(public val more: Boolean) : PdshHostAction {
        override val wire: String = "tonoAccount.activity"
    }

    /** Open 模型服务 on [kind] (明细 › 配置模型). */
    public data class OpenModelService(public val kind: com.phonedsh.ui.page.ModelServiceKind) : PdshHostAction {
        override val wire: String = "modelService.open"
    }

    /** The credits notice (§11) was dismissed. */
    public data object TonoAccountDismissCreditsNotice : PdshHostAction {
        override val wire: String = "tonoAccount.dismissCreditsNotice"
    }

    /** Tono 账号 → 云端任务 → 接收其他设备的任务: the host stores the switch and registers or deletes this phone. */
    public data class TonoAccountSetCloudTasks(public val enabled: Boolean) : PdshHostAction {
        override val wire: String = "tonoAccount.cloudTasks"
    }

    /** DEBUG-only Tono deployment switch (§12): `dev = false` → production, `dev = true` → dev staging. */
    public data class TonoAccountSwitchEnvironment(public val dev: Boolean) : PdshHostAction {
        override val wire: String = "tonoAccount.switchEnvironment"
    }

    /** Persist the web-search switch position. */
    public data class SetWebSearchEnabled(public val enabled: Boolean) : PdshHostAction {
        override val wire: String = "websearch.toggle"
    }

    /** Persist the selected web-search backend. */
    public data class SelectWebSearchBackend(public val id: String) : PdshHostAction {
        override val wire: String = "websearch.backend"
    }

    /** 用哪一份搜索: follow the model service, or the page's own Search/Fetch service. */
    public data class SetWebSearchMode(public val mode: WebSearchMode) : PdshHostAction {
        override val wire: String = "websearch.mode"
    }

    /** Commit the typed Search/Fetch base URL; the host validates and normalizes it. */
    public data class CommitWebSearchAddress(public val address: String) : PdshHostAction {
        override val wire: String = "websearch.address"
    }

    /**
     * Store the pasted Search/Fetch key for the committed address.
     *
     * The payload is the secret itself, handed to the host once; [toString] never
     * prints it, so a log line or crash report built from this value stays clean.
     */
    public class CommitWebSearchKey(public val key: String) : PdshHostAction {
        override val wire: String = "websearch.key"

        override fun equals(other: Any?): Boolean = other is CommitWebSearchKey && other.key == key

        override fun hashCode(): Int = key.hashCode()

        override fun toString(): String = "CommitWebSearchKey(key=***)"
    }

    /** 清除密钥 was confirmed. */
    public data object ClearWebSearchKey : PdshHostAction {
        override val wire: String = "websearch.key.clear"
    }

    /** 删除这个搜索服务 was confirmed. */
    public data object RemoveWebSearchConfiguration : PdshHostAction {
        override val wire: String = "websearch.remove"
    }

    /** Persist one MCP server draft. */
    public data class SaveMcpServer(public val draft: MCPServerDraft) : PdshHostAction {
        override val wire: String = "mcp.save"
    }

    /** Remove one saved MCP server by id/name. */
    public data class DeleteMcpServer(public val id: String) : PdshHostAction {
        override val wire: String = "mcp.delete"
    }

    /** Write a fresh token-free diagnostics report to app cache. */
    public data object WriteDiagnosticsExport : PdshHostAction {
        override val wire: String = "export.write"
    }

    /** Share the latest written diagnostics report via Android share sheet. */
    public data object ShareDiagnosticsExport : PdshHostAction {
        override val wire: String = "export.share"
    }

    /** Stop the local engine after the inline confirmation. */
    public data object StopRuntime : PdshHostAction {
        override val wire: String = "runtime.stop"
    }

    /** Start a stopped engine. */
    public data object RestartRuntime : PdshHostAction {
        override val wire: String = "runtime.restart"
    }

    /** Re-read the runtime snapshot. */
    public data object RefreshRuntime : PdshHostAction {
        override val wire: String = "runtime.refresh"
    }

    /**
     * Run one command from the commands page's form.
     *
     * The form is local view state; this action is the person's 运行 gesture with
     * the command, the working directory and the arguments they typed. A host
     * with no exec entry point answers with that fact (and the page keeps the
     * form), instead of handing a live-looking button to nothing.
     */
    public data class RunShellCommand(
        public val command: String,
        public val workingDirectory: String,
        public val arguments: String,
    ) : PdshHostAction {
        override val wire: String = "shell.run"
    }

    /** Re-read the allow list. */
    public data object RefreshEgress : PdshHostAction {
        override val wire: String = "egress.refresh"
    }

    /** Read one tool-written file for the workbench preview. */
    public data class OpenWorkbenchFile(public val path: String) : PdshHostAction {
        override val wire: String = "workbench.read"
    }

    /** Retry the engine start from the Web surface's failure panel. */
    public data object RetryWebSurface : PdshHostAction {
        override val wire: String = "websurface.retry"
    }

    /**
     * Re-read this session's activity: its background jobs and its schedules.
     *
     * One action, not two, because the baseline reads both with one call: both
     * chat sheets pass `management.refreshActivity(sessionID:)`
     * (`ChatPage.swift:441` and `:449`), which fills `jobs` and `scheduleRecords`
     * together. A host that owns that read fills `ChatSubpageFacts.jobs`/
     * `.schedules` after performing it; a host that does not reports the handoff
     * back as one honest line instead of moving the facts.
     */
    public data object RefreshSessionActivity : PdshHostAction {
        override val wire: String = "activity.refresh"
    }
}
