// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.deviceapp.DeviceAppFileEntry
import com.phonedsh.bot.deviceapp.DeviceAppRules
import com.phonedsh.bot.deviceapp.DeviceAppTools
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

public data class DeviceAppBinaryFile(
    public val path: String,
    public val bytes: ByteArray,
) {
    public val sha256: String
        get() = DeviceAppRules.sha256Hex(bytes)

    override fun equals(other: Any?): Boolean =
        other is DeviceAppBinaryFile && path == other.path && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * path.hashCode() + bytes.contentHashCode()
}

public data class DeviceAppBundle(
    public val name: String,
    public val files: List<DeviceAppBinaryFile>,
    public val digest: String,
) {
    public companion object {
        public fun validate(bundle: DeviceAppBundle): String? {
            if (!DeviceAppRules.isValidName(bundle.name)) return "invalid app name"
            if (bundle.files.size !in 1..DeviceAppRules.MAX_FILES) {
                return "a bundle has 1 to ${DeviceAppRules.MAX_FILES} files"
            }
            val paths = bundle.files.map { it.path }
            if (paths.toSet().size != paths.size) return "duplicate file path"
            if ("main.py" !in paths || "app.json" !in paths) return "main.py and app.json are required"
            var total = 0
            for (file in bundle.files) {
                if (!DeviceAppRules.isValidPath(file.path)) return "invalid file path"
                if (file.bytes.size > DeviceAppRules.FILE_MAX_BYTES) return "file too large"
                total += file.bytes.size
            }
            if (total > DeviceAppRules.MAX_APP_BYTES) return "app too large"
            val entries = bundle.files.map { DeviceAppFileEntry(it.path, it.bytes.size, it.sha256) }
            if (bundle.digest != DeviceAppRules.manifestDigest(entries)) {
                return "declared digest does not match the files"
            }
            return null
        }
    }
}

public sealed class DeviceAppInstallException(message: String) : Exception(message) {
    public class InvalidBundle(public val reason: String) : DeviceAppInstallException(reason)

    public class DeviceRefused(public val tool: String, public val code: String) :
        DeviceAppInstallException("$tool refused: $code")

    public class NotExecuted(public val tool: String, public val stage: String, public val status: String) :
        DeviceAppInstallException("$tool not executed ($stage/$status)")

    public class CallFailed(public val tool: String, public val detail: String) :
        DeviceAppInstallException("$tool failed: $detail")

    public class LinkBusyError(public val tool: String) : DeviceAppInstallException("$tool: link busy")

    public class ProtocolViolation(public val detail: String) : DeviceAppInstallException(detail)

    public class DigestMismatch(public val reported: String) :
        DeviceAppInstallException("digest mismatch: $reported")

    public class CommitNotInstalled : DeviceAppInstallException("commit not installed")

    public class CommitOutcomeUnknown : DeviceAppInstallException("commit outcome unknown")

    public class TooManyResumes : DeviceAppInstallException("too many resumes")
}

public data class DeviceAppInstallResult(
    public val name: String,
    public val digest: String,
    public val resumes: Int,
    public val confirmedByInfo: Boolean,
    public val calls: Int,
)

/**
 * Adaptive-chunking MicroPython DeviceApp installer (`spec/device/v1/device-app.md` §6-§7):
 * - Starts at `512 B` per `app.put`, halves down to `128 B` on lost reply, resumes via `app.begin`
 *   (up to [maxResumes] = 8).
 * - Sends `app.commit` ONCE with a single idempotency key; on lost outcome settles via `app.info`
 *   by `(name, digest)` up to [infoAttempts] = 3 times.
 * - Maps `no_space` + `"memory"` message to `"no_memory"`.
 * - Prunes ONLY staging keys (`app.begin`/`app.put`/`app.abort`), NEVER `app.commit`.
 */
public class DeviceAppInstaller(
    public val installId: UUID = UUID.randomUUID(),
    public val maxResumes: Int = 8,
    public val infoAttempts: Int = 3,
    private val pruneStaging: (keys: List<String>) -> Unit = {},
    private val diagnostic: (line: String) -> Unit = {},
    private val callTool: suspend (name: String, arguments: JsonValue, idempotencyKey: String) -> LinkCallOutcome,
) {
    public fun key(callNumber: Int): String = "devapp.${installId.toString().lowercase()}.$callNumber"

    public suspend fun install(bundle: DeviceAppBundle): DeviceAppInstallResult {
        val problem = DeviceAppBundle.validate(bundle)
        if (problem != null) throw DeviceAppInstallException.InvalidBundle(problem)
        val run = Run(bundle)
        return try {
            val result = run.perform()
            pruneStaging(run.stagingKeys.toList())
            result
        } catch (t: Throwable) {
            if (!run.committed) run.abortBestEffort()
            pruneStaging(run.stagingKeys.toList())
            throw t
        }
    }

    private sealed interface Step {
        data class Ok(val result: JsonObject) : Step
        data object Lost : Step
        data class Refused(val code: String) : Step
    }

    private inner class Run(private val bundle: DeviceAppBundle) {
        private val files: List<DeviceAppBinaryFile> = bundle.files.sortedWith { a, b ->
            compareUtf8Bytes(a.path, b.path)
        }
        val stagingKeys = ArrayList<String>()
        var committed = false
        private var number = 0
        private var session: String? = null
        private var chunk = DeviceAppRules.TRANSFER_CHUNK_BYTES
        private var ceiling = DeviceAppRules.TRANSFER_CHUNK_BYTES
        private var resumes = 0
        private var calls = 0

        suspend fun perform(): DeviceAppInstallResult {
            var next = establish()
            while (true) {
                val file = files.firstOrNull { (next[it.path] ?: 0) < it.bytes.size } ?: break
                val id = session ?: throw DeviceAppInstallException.ProtocolViolation("no session")
                val offset = next[file.path] ?: 0
                val end = minOf(offset + chunk, file.bytes.size)
                val slice = file.bytes.copyOfRange(offset, end)
                val b64 = Base64.getEncoder().encodeToString(slice)
                val step = call(
                    DeviceAppTools.PUT,
                    JsonObject(
                        linkedMapOf(
                            "session" to JsonString(id),
                            "path" to JsonString(file.path),
                            "offset" to JsonNumber(offset.toString()),
                            "data" to JsonString(b64),
                        ),
                    ),
                )
                when (step) {
                    is Step.Ok -> {
                        val nextOffset = (step.result["next_offset"] as? JsonNumber)?.asLongOrNull()?.toInt()
                        if (nextOffset != end) {
                            throw DeviceAppInstallException.ProtocolViolation("app.put: next_offset is not $end")
                        }
                        next[file.path] = end
                    }
                    is Step.Lost -> {
                        ceiling = maxOf(DeviceAppRules.MIN_CHUNK_BYTES, ceiling / 2)
                        spendResume()
                        next = establish()
                    }
                    is Step.Refused -> {
                        if (step.code == "bad_session") {
                            spendResume()
                            next = establish()
                        } else {
                            throw DeviceAppInstallException.DeviceRefused(DeviceAppTools.PUT, step.code)
                        }
                    }
                }
            }
            return commit()
        }

        private suspend fun establish(): MutableMap<String, Int> {
            while (true) {
                val fileList = JsonArray(
                    files.map { f ->
                        JsonObject(
                            linkedMapOf(
                                "path" to JsonString(f.path),
                                "size" to JsonNumber(f.bytes.size.toString()),
                                "sha256" to JsonString(f.sha256),
                            ),
                        )
                    },
                )
                val step = call(
                    DeviceAppTools.BEGIN,
                    JsonObject(
                        linkedMapOf(
                            "name" to JsonString(bundle.name),
                            "files" to fileList,
                        ),
                    ),
                )
                when (step) {
                    is Step.Lost -> spendResume()
                    is Step.Refused -> throw DeviceAppInstallException.DeviceRefused(DeviceAppTools.BEGIN, step.code)
                    is Step.Ok -> {
                        val id = (step.result["session"] as? JsonString)?.value
                        val max = (step.result["chunk_max"] as? JsonNumber)?.asLongOrNull()?.toInt()
                        val table = (step.result["next"] as? JsonObject)?.members
                        if (id == null || !isSessionId(id) ||
                            max == null || max !in 1..DeviceAppRules.MAX_CHUNK_BYTES ||
                            table == null
                        ) {
                            throw DeviceAppInstallException.ProtocolViolation("app.begin: bad session, chunk_max or next")
                        }
                        val next = LinkedHashMap<String, Int>()
                        for (file in files) {
                            val offset = (table[file.path] as? JsonNumber)?.asLongOrNull()?.toInt()
                            if (offset == null || offset !in 0..file.bytes.size) {
                                throw DeviceAppInstallException.ProtocolViolation("app.begin: bad next offset for ${file.path}")
                            }
                            next[file.path] = offset
                        }
                        session = id
                        chunk = minOf(max, ceiling)
                        return next
                    }
                }
            }
        }

        private suspend fun commit(): DeviceAppInstallResult {
            val id = session ?: throw DeviceAppInstallException.ProtocolViolation("no session")
            // Single key, single send: NEVER repeated.
            val step = try {
                call(
                    DeviceAppTools.COMMIT,
                    JsonObject(
                        linkedMapOf(
                            "session" to JsonString(id),
                            "digest" to JsonString(bundle.digest),
                        ),
                    ),
                )
            } catch (_: DeviceAppInstallException.CallFailed) {
                Step.Lost
            }
            return when (step) {
                is Step.Ok -> {
                    committed = true
                    val reported = (step.result["digest"] as? JsonString)?.value.orEmpty()
                    if (reported != bundle.digest) {
                        throw DeviceAppInstallException.DigestMismatch(reported)
                    }
                    DeviceAppInstallResult(bundle.name, bundle.digest, resumes, confirmedByInfo = false, calls = calls)
                }
                is Step.Refused -> throw DeviceAppInstallException.DeviceRefused(DeviceAppTools.COMMIT, step.code)
                is Step.Lost -> {
                    for (attempt in 0 until infoAttempts) {
                        val reply = try {
                            call(DeviceAppTools.INFO, JsonObject(emptyMap()))
                        } catch (_: DeviceAppInstallException.CallFailed) {
                            Step.Lost
                        }
                        when (reply) {
                            is Step.Ok -> {
                                val apps = (reply.result["apps"] as? JsonArray)?.values.orEmpty()
                                val installed = apps.any { item ->
                                    val obj = (item as? JsonObject)?.members
                                    (obj?.get("name") as? JsonString)?.value == bundle.name &&
                                        (obj["digest"] as? JsonString)?.value == bundle.digest
                                }
                                if (!installed) throw DeviceAppInstallException.CommitNotInstalled()
                                committed = true
                                return DeviceAppInstallResult(
                                    bundle.name,
                                    bundle.digest,
                                    resumes,
                                    confirmedByInfo = true,
                                    calls = calls,
                                )
                            }
                            is Step.Lost -> continue
                            is Step.Refused -> throw DeviceAppInstallException.DeviceRefused(DeviceAppTools.INFO, reply.code)
                        }
                    }
                    committed = true
                    throw DeviceAppInstallException.CommitOutcomeUnknown()
                }
            }
        }

        private suspend fun call(tool: String, arguments: JsonValue): Step {
            currentCoroutineContext().ensureActive()
            number++
            calls++
            val callKey = key(number)
            if (tool in DeviceAppTools.staging) stagingKeys.add(callKey)
            val outcome = try {
                callTool(tool, arguments, callKey)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: LinkBusy) {
                throw DeviceAppInstallException.LinkBusyError(tool)
            } catch (t: Throwable) {
                throw DeviceAppInstallException.CallFailed(tool, t.message ?: t.javaClass.simpleName)
            }
            return when (outcome) {
                is LinkCallOutcome.OutcomeUnknown -> {
                    diagnostic("lost tool=$tool outcome_unknown message=${outcome.message.take(120)}")
                    Step.Lost
                }
                is LinkCallOutcome.Running -> {
                    diagnostic("lost tool=$tool still running")
                    Step.Lost
                }
                is LinkCallOutcome.NotExecuted ->
                    throw DeviceAppInstallException.NotExecuted(tool, outcome.stage, outcome.status)
                is LinkCallOutcome.Completed -> {
                    val replyObj = outcome.reply as? JsonObject
                        ?: throw DeviceAppInstallException.ProtocolViolation("$tool: reply is not an object")
                    when ((replyObj["status"] as? JsonString)?.value) {
                        "outcome_unknown" -> {
                            diagnostic("lost tool=$tool reply=outcome_unknown")
                            Step.Lost
                        }
                        "completed" -> {
                            val result = replyObj["result"] as? JsonObject
                                ?: throw DeviceAppInstallException.ProtocolViolation("$tool: result is not an object")
                            val ok = (result["ok"] as? JsonBool)?.value
                                ?: throw DeviceAppInstallException.ProtocolViolation("$tool: result missing ok")
                            if (ok) {
                                Step.Ok(result)
                            } else {
                                val rawCode = (result["code"] as? JsonString)?.value
                                val rawMsg = (result["message"] as? JsonString)?.value
                                val mapped = refusalCode(rawCode, rawMsg)
                                diagnostic("refused tool=$tool code=${rawCode ?: "?"} message=${rawMsg.orEmpty().take(120)}")
                                Step.Refused(mapped)
                            }
                        }
                        "failed" -> {
                            val result = replyObj["result"] as? JsonObject
                            if (result != null && (result["ok"] as? JsonBool)?.value == false) {
                                Step.Refused(
                                    refusalCode(
                                        (result["code"] as? JsonString)?.value,
                                        (result["message"] as? JsonString)?.value,
                                    ),
                                )
                            } else {
                                Step.Refused("bad_request")
                            }
                        }
                        else -> throw DeviceAppInstallException.ProtocolViolation("$tool: unknown reply status")
                    }
                }
            }
        }

        private fun spendResume() {
            resumes++
            if (resumes > maxResumes) throw DeviceAppInstallException.TooManyResumes()
        }

        suspend fun abortBestEffort() {
            val id = session ?: return
            number++
            val callKey = key(number)
            stagingKeys.add(callKey)
            runCatching {
                callTool(DeviceAppTools.ABORT, JsonObject(linkedMapOf("session" to JsonString(id))), callKey)
            }
        }
    }

    public companion object {
        internal fun refusalCode(code: String?, message: String?): String {
            val effective = code ?: "bad_request"
            if (effective == "no_space" && message.orEmpty().lowercase().contains("memory")) {
                return "no_memory"
            }
            return effective
        }

        internal fun isSessionId(value: String): Boolean =
            value.length == 8 && value.all { it in '0'..'9' || it in 'a'..'f' }

        private fun compareUtf8Bytes(lhs: String, rhs: String): Int {
            val a = lhs.toByteArray(Charsets.UTF_8)
            val b = rhs.toByteArray(Charsets.UTF_8)
            val len = minOf(a.size, b.size)
            for (i in 0 until len) {
                val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return a.size - b.size
        }
    }
}
