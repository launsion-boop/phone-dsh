// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.team.BotTeammateAuthor

/** P26 host tools of `device-app-v1` (`spec/device/v1/device-app.md` §7). */
public object DeviceAppToolNames {
    public const val STAGE: String = "DeviceAppStage"
    public const val INSTALL: String = "DeviceAppInstall"
    public const val LIST: String = "DeviceAppList"
    public const val REMOVE: String = "DeviceAppRemove"

    public val all: List<String> = listOf(STAGE, INSTALL, LIST, REMOVE)

    public fun handles(name: String): Boolean = name in all
}

/** One source file of a candidate bundle. [content] is UTF-8 text. */
public data class DeviceAppFile(
    public val path: String,
    public val content: String,
) {
    public val data: ByteArray
        get() = content.toByteArray(Charsets.UTF_8)
}

/** One line of the §4 manifest digest input: path, byte size, lowercase sha256. */
public data class DeviceAppFileEntry(
    public val path: String,
    public val size: Int,
    public val sha256: String,
)

/** First violation of the static check (§9). `line` is 0 for `size` and `exit_path`. */
public data class DeviceAppValidationFailure(
    public val code: String,
    public val path: String,
    public val line: Int,
    public val message: String? = null,
)

/** The parts of `app.json` the host shows in the approval card. */
public data class DeviceAppManifestSummary(
    public val name: String,
    public val title: String,
    public val version: Int,
    public val perms: List<String>,
)

/** What the injected installer receives. Built only after user approval. */
public data class DeviceAppInstallRequest(
    public val installId: String,
    public val deviceKey: String,
    public val manifest: DeviceAppManifestSummary,
    public val files: List<DeviceAppFile>,
    public val entries: List<DeviceAppFileEntry>,
    public val digest: String,
)

/** What the injected installer observed. Only [Installed] is a success. */
public sealed interface DeviceAppInstallOutcome {
    public data class Installed(public val digest: String) : DeviceAppInstallOutcome

    public data class Failed(public val code: String, public val message: String) : DeviceAppInstallOutcome

    public data class OutcomeUnknown(public val message: String) : DeviceAppInstallOutcome
}

/** One app of the device's `app.info` reply (`device-app.md` §5). */
public data class DeviceAppListedApp(
    public val name: String,
    public val title: String? = null,
    public val version: Int? = null,
    public val running: Boolean = false,
)

/** Outcome of `DeviceAppList`'s injected reader. */
public sealed interface DeviceAppListOutcome {
    public data class Apps(public val apps: List<DeviceAppListedApp>) : DeviceAppListOutcome

    public data class Failed(public val code: String, public val message: String) : DeviceAppListOutcome
}

/** What the injected remover receives. Built only after approval. */
public data class DeviceAppRemoveRequest(
    public val deviceKey: String,
    public val name: String,
)

/** What the injected remover observed. Only [Removed] is a success. */
public sealed interface DeviceAppRemoveOutcome {
    public data class Removed(public val wasRunning: Boolean) : DeviceAppRemoveOutcome

    public data class Failed(public val code: String, public val message: String) : DeviceAppRemoveOutcome

    public data class OutcomeUnknown(public val message: String) : DeviceAppRemoveOutcome
}

public enum class DeviceAppAuditAction(public val wire: String) {
    INSTALL("install"),
    REMOVE("remove"),
}

/** Durable `ui.system_event` payload for `device.app.install` / `device.app.remove`. */
public data class DeviceAppInstallAudit(
    public val deviceKey: String,
    public val manifest: DeviceAppManifestSummary,
    public val digest: String,
    public val files: List<DeviceAppFileEntry>,
    public val author: BotTeammateAuthor,
    public val action: DeviceAppAuditAction = DeviceAppAuditAction.INSTALL,
    public val wasRunning: Boolean = false,
) {
    public fun eventData(): JsonObject {
        if (action == DeviceAppAuditAction.REMOVE) {
            val fields = LinkedHashMap<String, JsonValue>()
            fields["event"] = JsonString(REMOVE_EVENT)
            fields["device"] = JsonString(deviceKey)
            fields["name"] = JsonString(manifest.name)
            fields["was_running"] = JsonBool(wasRunning)
            if (manifest.title.isNotEmpty()) {
                fields["title"] = JsonString(manifest.title)
            }
            fields["author"] = author.toJson()
            return JsonObject(fields)
        }
        val fields = LinkedHashMap<String, JsonValue>()
        fields["event"] = JsonString(INSTALL_EVENT)
        fields["device"] = JsonString(deviceKey)
        fields["name"] = JsonString(manifest.name)
        fields["title"] = JsonString(manifest.title)
        fields["version"] = JsonNumber(manifest.version.toString())
        fields["digest"] = JsonString(digest)
        fields["files"] = JsonArray(
            files.map { entry ->
                JsonObject(
                    linkedMapOf(
                        "path" to JsonString(entry.path),
                        "size" to JsonNumber(entry.size.toString()),
                        "sha256" to JsonString(entry.sha256),
                    ),
                )
            },
        )
        fields["author"] = author.toJson()
        return JsonObject(fields)
    }

    public companion object {
        public const val INSTALL_EVENT: String = "device.app.install"
        public const val REMOVE_EVENT: String = "device.app.remove"
    }
}
