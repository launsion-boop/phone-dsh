// phone-dsh — :dsh / com.phonedsh.dsh.localexec: the `phone` tool's catalog dispatch.
// SPDX-License-Identifier: MIT
//
// ---- why the catalog lives here ----
// `phone` is the one advertised host tool (`accelerator:phone`), and its
// documented contract is `phone <tool> <args...>`. Until now `info` was the only
// tool. The local environment is the second one, and it is a *host tool*, not an
// accelerator: it writes, so it must not join the read-only accelerator set
// (exec.md §3) and it must not invent a capability string (channel.md §4.1).
//
// The discovery half of that is `ubuntu-probe`: the Worker asks
// `phone ubuntu probe` at boot and registers the `ubuntu` command only when the
// answer says the tool is there. This class is the answering half.
//
// ---- the refusal stays the same shape ----
// An argv that is neither `phone info` nor `phone ubuntu ...` is refused with
// the existing `unsupported` code and a message that now names both tools. The
// Worker turns that into 127 `not-available` for `phone`, so an old host that
// has no environment keeps answering exactly what it answered before.

package com.phonedsh.dsh.localexec

import com.phonedsh.dsh.host.PhoneCapabilityDispatcher
import com.phonedsh.dsh.host.PhoneInfoTool
import com.phonedsh.dsh.host.PhoneToolEnvelope
import com.phonedsh.dsh.host.PhoneToolError
import com.phonedsh.dsh.tools.PhoneTool
import com.phonedsh.dsh.tools.ToolInvocation
import com.phonedsh.dsh.tools.ToolOutcome
import java.util.Base64
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * The host's `phone` tool surface: `info`, the local `ubuntu` environment, and
 * the injected native `phone.*` capabilities ([capabilities]).
 *
 * @param info the read-only device-fact tool; the default is the production
 *   `phone info`.
 * @param ubuntu the local-environment tool. Null keeps the old single-tool
 *   behaviour (and the old refusal), which is what a test that only exercises
 *   `phone info` wants.
 * @param capabilities native Android `phone.*` capability dispatcher injected
 *   by `:app`; null keeps legacy `info` + `ubuntu` only behaviour.
 */
class UbuntuPhoneCatalog(
    private val info: PhoneTool = PhoneInfoTool(),
    private val ubuntu: PhoneTool? = null,
    private val capabilities: PhoneCapabilityDispatcher? = null,
) : PhoneTool {
    override suspend fun invoke(invocation: ToolInvocation): ToolOutcome {
        val argv = try {
            JSONObject(invocation.argumentsJson).getJSONArray("argv")
        } catch (_: RuntimeException) {
            return ToolOutcome.Failure(PhoneInfoTool.CODE_UNSUPPORTED, MESSAGE_UNSUPPORTED)
        }
        if (argv.length() >= 1 && argv.optString(0) != PhoneInfoTool.NAME) {
            return ToolOutcome.Failure(PhoneInfoTool.CODE_UNSUPPORTED, MESSAGE_UNSUPPORTED)
        }
        if (argv.length() == 2 && argv.optString(1) == PhoneInfoTool.COMMAND_INFO) {
            return info.invoke(invocation)
        }
        val ubuntuTool = ubuntu
        if (ubuntuTool != null && argv.length() >= 3 && argv.optString(1) == UbuntuHostTool.UBUNTU_TOOL) {
            return ubuntuTool.invoke(invocation)
        }
        val dispatcher = capabilities
        if (dispatcher != null && argv.length() >= 2) {
            val rawSub = argv.opt(1) as? String
            if (!rawSub.isNullOrEmpty()) {
                val normalizedTool = rawSub.removePrefix(PHONE_TOOL_PREFIX)
                if (normalizedTool != UbuntuHostTool.UBUNTU_TOOL &&
                    normalizedTool in dispatcher.supportedTools
                ) {
                    return dispatchCapability(dispatcher, normalizedTool, argv)
                }
            }
        }
        return ToolOutcome.Failure(PhoneInfoTool.CODE_UNSUPPORTED, MESSAGE_UNSUPPORTED)
    }

    private suspend fun dispatchCapability(
        dispatcher: PhoneCapabilityDispatcher,
        tool: String,
        argv: JSONArray,
    ): ToolOutcome {
        val argumentsJson = extractArgumentsJson(argv)
            ?: return execEnvelopeOutcome(
                tool = tool,
                rawEnvelope = PhoneToolEnvelope.failure(
                    tool = tool,
                    error = PhoneToolError.InvalidArguments("用法: phone <tool> [<json> | --json <json>]"),
                ),
            )

        val rawEnvelope = try {
            dispatcher.dispatch(tool, argumentsJson)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PhoneToolEnvelope.failure(
                tool = tool,
                error = PhoneToolError.Unavailable(null, failure.javaClass.simpleName),
            )
        }
        return execEnvelopeOutcome(tool = tool, rawEnvelope = rawEnvelope)
    }

    private fun extractArgumentsJson(argv: JSONArray): String? = when (argv.length()) {
        2 -> "{}"
        3 -> argv.opt(2) as? String
        4 -> {
            val flag = argv.opt(2) as? String
            val payload = argv.opt(3) as? String
            if (flag == FLAG_JSON && payload != null) payload else null
        }
        else -> null
    }

    private fun execEnvelopeOutcome(tool: String, rawEnvelope: String): ToolOutcome {
        val bounded = PhoneToolEnvelope.enforceSizeLimit(tool, rawEnvelope)
        val (finalEnvelope, exitCode) = try {
            val parsed = JSONObject(bounded)
            val okValue = parsed.opt("ok")
            if (okValue is Boolean) {
                bounded to if (okValue) 0 else 1
            } else {
                PhoneToolEnvelope.failure(
                    tool = tool,
                    error = PhoneToolError.Unavailable(null, "invalid_envelope"),
                ) to 1
            }
        } catch (_: JSONException) {
            PhoneToolEnvelope.failure(
                tool = tool,
                error = PhoneToolError.Unavailable(null, "invalid_envelope"),
            ) to 1
        }
        val stdout = Base64.getEncoder().encodeToString(
            (finalEnvelope + "\n").toByteArray(Charsets.UTF_8),
        )
        val result = JSONObject()
            .put("status", "exited")
            .put("code", exitCode)
            .put("signal", JSONObject.NULL)
            .put("quiescent", true)
            .put("stdout", stdout)
            .put("stderr", "")
        return ToolOutcome.Success(result.toString())
    }

    companion object {
        private const val PHONE_TOOL_PREFIX: String = "phone."
        private const val FLAG_JSON: String = "--json"

        /** Stable refusal for every shape this catalog does not implement. */
        const val MESSAGE_UNSUPPORTED: String =
            "only `phone info` and `phone ubuntu <probe|run|status|fetch|close>` are implemented"
    }
}
