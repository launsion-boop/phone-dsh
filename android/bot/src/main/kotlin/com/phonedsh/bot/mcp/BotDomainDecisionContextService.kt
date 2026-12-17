// SPDX-License-Identifier: MIT
package com.phonedsh.bot.mcp

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.bot.BotJson
import com.phonedsh.bot.memory.BotMemory
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.max

/**
 * Android host implementation of `BotDecisionContextPort`
 * (`spec/bot/v2/decision-context.md`, `decision-material.schema.json`).
 *
 * Selects bounded memory materials for the claimed Bot/session without
 * granting any permissions or crossing Bot boundaries.
 */
public class BotDomainDecisionContextService(
    private val memoryForBot: (String) -> BotMemory,
    private val permissionRevision: (botId: String, sessionId: String) -> String = { _, _ -> "rev:android:0" },
    private val now: () -> Long = { System.currentTimeMillis() },
    private val nextRequestId: () -> String = { UUID.randomUUID().toString().replace("-", "").take(16) },
) : BotDecisionContextPort {

    override suspend fun materials(request: BotDecisionRequest): JsonValue {
        validate(request)
        val maxMaterials = request.maxMaterials.coerceIn(1L, MAX_MATERIALS.toLong()).toInt()
        val maxCharacters = request.maxCharacters.coerceIn(MIN_CHARACTERS.toLong(), MAX_CHARACTERS.toLong()).toInt()
        val maxSnippet = request.maxSnippetCharacters.coerceIn(MIN_SNIPPET.toLong(), MAX_SNIPPET.toLong()).toInt()
        val deadlineMs = request.deadlineMs.coerceIn(MIN_DEADLINE_MS.toLong(), MAX_DEADLINE_MS.toLong())

        val requestId = sanitizeId(nextRequestId()).ifEmpty { "req" }
        val startAuth = boundedCodePoints(
            permissionRevision(request.botId, request.sessionId).ifBlank { "unknown" },
            128,
        )
        val query = boundedCodePoints(request.query, 600).trim()
        if (query.isEmpty()) {
            return buildBlock(
                request = request,
                requestId = requestId,
                authorizationRevision = startAuth,
                maxMaterials = maxMaterials,
                maxCharacters = maxCharacters,
                maxSnippet = maxSnippet,
                deadlineMs = deadlineMs,
                materials = emptyList(),
                truncated = false,
                canceled = false,
            )
        }

        val memory = try {
            memoryForBot(request.botId)
        } catch (_: Throwable) {
            throw BotDecisionContextException("material-unavailable", "memory-unavailable")
        }

        val recallLimit = (maxMaterials * 4).coerceIn(16, 24)
        val page = try {
            memory.recallPage(query = query, limit = recallLimit, scope = null)
        } catch (_: Throwable) {
            throw BotDecisionContextException("material-unavailable", "memory-recall-failed")
        }

        val wantedScopes = request.scopes.toSet()
        val candidates = page.hits.filter { it.scope.wire in wantedScopes }

        val materials = ArrayList<JsonObject>()
        var usedCharacters = 0
        var usedSnippetChars = 0
        var omitted = 0

        for (hit in candidates) {
            if (materials.size >= maxMaterials) {
                omitted += 1
                continue
            }
            if (!validMemoryPath(hit.path) || hit.version < 1) {
                continue
            }
            val ref = "memory:${hit.path}@v${hit.version}"
            if (!MEMORY_REF_REGEX.matches(ref)) {
                continue
            }
            val snippet = sanitizedSnippet(hit.snippet, maxSnippet)
            if (snippet.isEmpty()) {
                continue
            }
            val evidence = hit.evidence
                .filter { it.length <= 128 && RECORD_REF_REGEX.matches(it) }
                .take(2)
            val snippetLen = codePointLength(snippet)
            val cost = snippetLen + codePointLength(ref) + codePointLength(hit.path) +
                evidence.sumOf { codePointLength(it) } + 64
            if (usedCharacters + cost > maxCharacters || usedSnippetChars + snippetLen > maxCharacters) {
                omitted += 1
                continue
            }
            usedCharacters += cost
            usedSnippetChars += snippetLen

            val materialId = "mat:$requestId:${materials.size + 1}"
            materials += BotJson.objectOf(
                "material_id" to JsonString(materialId),
                "ref" to JsonString(ref),
                "path" to JsonString(hit.path),
                "scope" to JsonString(hit.scope.wire),
                "version" to JsonNumber(hit.version.toString()),
                "updated_at_ms" to JsonNumber(max(0L, hit.updatedAtMs).toString()),
                "snippet" to JsonString(snippet),
                "evidence" to JsonArray(evidence.map(::JsonString)),
                "selection_reason" to JsonString(if (hit.matched) "match" else "recency"),
                "state" to JsonString("current"),
            )
        }

        val endAuth = boundedCodePoints(
            permissionRevision(request.botId, request.sessionId).ifBlank { "unknown" },
            128,
        )
        if (endAuth != startAuth) {
            return buildBlock(
                request = request,
                requestId = requestId,
                authorizationRevision = endAuth,
                maxMaterials = maxMaterials,
                maxCharacters = maxCharacters,
                maxSnippet = maxSnippet,
                deadlineMs = deadlineMs,
                materials = emptyList(),
                truncated = true,
                canceled = true,
            )
        }

        return buildBlock(
            request = request,
            requestId = requestId,
            authorizationRevision = startAuth,
            maxMaterials = maxMaterials,
            maxCharacters = maxCharacters,
            maxSnippet = maxSnippet,
            deadlineMs = deadlineMs,
            materials = materials,
            truncated = omitted > 0 || page.total > page.hits.size,
            canceled = false,
        )
    }

    private fun buildBlock(
        request: BotDecisionRequest,
        requestId: String,
        authorizationRevision: String,
        maxMaterials: Int,
        maxCharacters: Int,
        maxSnippet: Int,
        deadlineMs: Long,
        materials: List<JsonObject>,
        truncated: Boolean,
        canceled: Boolean,
    ): JsonObject = BotJson.objectOf(
        "block_id" to JsonString("dm:$requestId"),
        "turn_id" to JsonString(request.turnId),
        "session_id" to JsonString(request.sessionId),
        "bot_id" to JsonString(request.botId),
        "stage" to JsonString(request.stage),
        "authorization_revision" to JsonString(authorizationRevision),
        "query_digest" to JsonString(sha256Digest(request.query)),
        "retrieved_at_ms" to JsonNumber(max(0L, now()).toString()),
        "materials" to JsonArray(materials),
        "limits" to BotJson.objectOf(
            "max_materials" to JsonNumber(maxMaterials.toString()),
            "max_characters" to JsonNumber(maxCharacters.toString()),
            "max_snippet_characters" to JsonNumber(maxSnippet.toString()),
            "deadline_ms" to JsonNumber(deadlineMs.toString()),
        ),
        "truncated" to JsonBool(truncated),
        "canceled" to JsonBool(canceled),
    )

    private fun validate(request: BotDecisionRequest) {
        if (request.botId.isEmpty() || codePointLength(request.botId) > 128) {
            throw BotDecisionContextException("invalid-request", "botId")
        }
        if (request.sessionId.isEmpty() || codePointLength(request.sessionId) > 64) {
            throw BotDecisionContextException("invalid-request", "sessionId")
        }
        if (request.turnId.isEmpty() || codePointLength(request.turnId) > 200) {
            throw BotDecisionContextException("invalid-request", "turnId")
        }
        if (request.step < 1L || request.step > 10_000L) {
            throw BotDecisionContextException("invalid-request", "step")
        }
        if (codePointLength(request.query) > 600) {
            throw BotDecisionContextException("invalid-request", "query too long")
        }
        if (request.scopes.isEmpty() || request.scopes.any { it != "user" && it != "agent" }) {
            throw BotDecisionContextException("invalid-request", "scopes")
        }
    }

    public companion object {
        private const val MAX_MATERIALS = 6
        private const val MIN_CHARACTERS = 240
        private const val MAX_CHARACTERS = 2_400
        private const val MIN_SNIPPET = 60
        private const val MAX_SNIPPET = 300
        private const val MIN_DEADLINE_MS = 100
        private const val MAX_DEADLINE_MS = 3_000

        private val RECORD_REF_REGEX =
            Regex("^record://(session/(?!\\.{1,2}#)[A-Za-z0-9._-]{1,64}#(0|[1-9][0-9]*)|event/[1-9][0-9]*)$")
        private val MEMORY_REF_REGEX =
            Regex("^memory:(?:user|agent)/[^\\s]{1,190}@v[1-9][0-9]*$")
        private val CONTROL_CHARS = Regex("[\\p{Cc}\\p{Cf}]")
        private val WHITESPACE = Regex("\\s+")
        private val ID_ALLOWED = Regex("[^A-Za-z0-9._:-]")

        internal fun validMemoryPath(path: String): Boolean {
            if (path.isEmpty() || codePointLength(path) > 200) return false
            if (path.contains('\n') || path.contains('\r') || path.contains('\\')) return false
            val segments = path.split('/')
            if (segments.size < 2) return false
            if (segments[0] != "user" && segments[0] != "agent") return false
            return segments.all { it.isNotEmpty() && it != "." && it != ".." }
        }

        internal fun sanitizedSnippet(value: String, limit: Int): String {
            val folded = value
                .replace(CONTROL_CHARS, " ")
                .replace(WHITESPACE, " ")
                .trim()
            return boundedCodePoints(folded, limit)
        }

        public fun sha256Digest(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                hex.append(String.format("%02x", b.toInt() and 0xff))
            }
            return "sha256:$hex"
        }

        private fun sanitizeId(raw: String): String =
            boundedCodePoints(raw.replace(ID_ALLOWED, ""), 110)

        private fun codePointLength(value: String): Int = value.codePointCount(0, value.length)

        private fun boundedCodePoints(value: String, limit: Int): String {
            if (codePointLength(value) <= limit) return value
            return value.substring(0, value.offsetByCodePoints(0, limit))
        }
    }
}
