// phone-dsh — :app: the independent Search/Fetch service the person configured.
// SPDX-License-Identifier: MIT
//
// Android half of iOS `PhoneWebSearchSettings` (`Sources/PhoneDSH/
// PhoneWebSearchSettings.swift`), under `spec/v1/gateway-independent-search.md` §5.
// The non-secret document `{version: 1, mode, baseUrl}` (plus whitelisted
// `credentialRef` when rotated to the alternate slot) lives in one private file;
// keys live only in [ApiKeyStore] under dedicated search slots, never the model
// account. An absent document is the follow-model default. A document this build
// cannot fully read is its own state: the page says so and both web tools stay off,
// so a broken search setup never falls back to the model key.
//
// Trust boundary: a key belongs to the base it was saved for. Address-only changes
// are refused while any search key exists, and atomic address+key replacement
// writes the new key into the opposite slot before atomically renaming the
// settings document so a failure leaves the previous address and key untouched.

package com.phonedsh.probe

import android.content.Context
import android.util.Log
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.gateway.IndependentSearchWebTools
import com.phonedsh.ui.page.maskKeySuffix
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** The document's `mode` member. */
internal enum class WebSearchSettingsMode(val wire: String) {
    FOLLOW_MODEL("follow-model"),
    SEARCH_API("search-api"),
    ;

    companion object {
        fun fromWire(value: String): WebSearchSettingsMode? = entries.firstOrNull { it.wire == value }
    }
}

/** One valid document: [baseUrl] is empty or canonical (§1). */
internal data class WebSearchSettings(
    val mode: WebSearchSettingsMode,
    val baseUrl: String,
)

/** What one read of the document found. */
internal sealed interface WebSearchSettingsRead {
    /** No document: the follow-model default. */
    data object Absent : WebSearchSettingsRead

    /** A valid document. */
    data class Stored(val settings: WebSearchSettings) : WebSearchSettingsRead

    /** A document exists but violates §5: report it and keep both tools off. */
    data object Unreadable : WebSearchSettingsRead
}

/**
 * The outcome of one page gesture.
 *
 * @param message the note-bar line, or `null` when nothing should be shown.
 * @param changed true when the document or the key really changed.
 */
internal data class WebSearchWriteResult(val message: String?, val changed: Boolean)

/**
 * The independent Search/Fetch settings.
 *
 * @param file the private document (`<filesDir>/settings/web-search.v1.json`).
 * @param keys the device key store; keys use [ACCOUNT] / [ALT_ACCOUNT] only.
 */
internal class WebSearchSettingsStore(
    private val file: File,
    private val keys: ApiKeyStore,
    private val cacheReads: Boolean = false,
    private val log: (String) -> Unit = { message -> Log.w(TAG, message) },
) {
    private var cachedInternal: InternalRead? = null
    private sealed interface InternalRead {
        data object Absent : InternalRead
        data class Stored(val settings: WebSearchSettings, val credentialRef: String) : InternalRead
        data object Unreadable : InternalRead
    }

    /** Reads the document; every failure is its own state. */
    @Synchronized
    fun read(): WebSearchSettingsRead = when (val internal = readInternal()) {
        InternalRead.Absent -> WebSearchSettingsRead.Absent
        is InternalRead.Stored -> WebSearchSettingsRead.Stored(internal.settings)
        InternalRead.Unreadable -> WebSearchSettingsRead.Unreadable
    }

    /** The active independent key's three-state fact. */
    @Synchronized
    fun keyState(): ApiKeyState = keys.read(activeAccountLocked())

    /** The injection path: the active independent key, read again on every request. */
    @Synchronized
    fun readKey(): String? = keys.readKey(activeAccountLocked())

    /** The last four characters of a usable key, for the page. */
    fun keyTail(): String? = (keyState() as? ApiKeyState.Valid)?.let { maskKeySuffix(it.value) }

    /** Selects which search the next engine start uses; the stored base and key stay. */
    @Synchronized
    fun setMode(mode: WebSearchSettingsMode): WebSearchWriteResult {
        val (current, slot) = when (val read = readInternal()) {
            InternalRead.Absent -> WebSearchSettings(WebSearchSettingsMode.FOLLOW_MODEL, "") to ACCOUNT
            is InternalRead.Stored -> read.settings to read.credentialRef
            InternalRead.Unreadable -> return refusedUnreadable()
        }
        if (current.mode == mode && file.isFile) return WebSearchWriteResult(null, false)
        if (!write(current.copy(mode = mode), slot)) return WebSearchWriteResult(NOT_SAVED, false)
        return WebSearchWriteResult(
            when (mode) {
                WebSearchSettingsMode.FOLLOW_MODEL -> "已切换为沿用模型服务的搜索；重启本地引擎后生效"
                WebSearchSettingsMode.SEARCH_API ->
                    "已切换为自己填的搜索服务；保存地址和密钥并重启本地引擎后生效"
            },
            true,
        )
    }

    /**
     * Stores a new base only when no old key can be attached to it (§5).
     * Even when the document is absent, both credential slots must be absent.
     */
    @Synchronized
    fun commitAddress(raw: String): WebSearchWriteResult {
        if (raw.isBlank()) return WebSearchWriteResult(null, false)
        val canonical = IndependentSearchWebTools.canonicalBase(raw)
            ?: return WebSearchWriteResult(INVALID_ADDRESS, false)
        val (current, _) = when (val read = readInternal()) {
            InternalRead.Absent -> WebSearchSettings(WebSearchSettingsMode.SEARCH_API, "") to ACCOUNT
            is InternalRead.Stored -> read.settings to read.credentialRef
            InternalRead.Unreadable -> return refusedUnreadable()
        }
        if (current.baseUrl == canonical) {
            return WebSearchWriteResult("地址没有变化：$canonical", false)
        }
        if (keys.read(ACCOUNT) != ApiKeyState.Absent || keys.read(ALT_ACCOUNT) != ApiKeyState.Absent) {
            return WebSearchWriteResult("换了地址，密钥要重新粘一次；原地址和密钥未改变", false)
        }
        if (!write(WebSearchSettings(WebSearchSettingsMode.SEARCH_API, canonical), ACCOUNT)) {
            return WebSearchWriteResult(NOT_SAVED, false)
        }
        return WebSearchWriteResult("已保存地址 $canonical；请再保存这个服务的密钥", true)
    }

    /** Stores the key for the stored base; never without one. */
    @Synchronized
    fun commitKey(raw: String, expectedBase: String): WebSearchWriteResult {
        val stored = readInternal() as? InternalRead.Stored
        val settings = stored?.settings
        if (settings == null || settings.mode != WebSearchSettingsMode.SEARCH_API || settings.baseUrl.isEmpty()) {
            return WebSearchWriteResult("请先保存搜索服务地址，再保存密钥；本次未保存", false)
        }
        if (settings.baseUrl != expectedBase) {
            return WebSearchWriteResult("地址已变化，请确认当前地址后重新保存密钥", false)
        }
        val activeSlot = stored.credentialRef
        when (keys.read(activeSlot)) {
            is ApiKeyState.Invalid, is ApiKeyState.Unreadable ->
                return WebSearchWriteResult("无法读取本机保存的搜索密钥，本次未覆盖", false)
            else -> Unit
        }
        try {
            keys.save(raw, activeSlot)
        } catch (_: IllegalArgumentException) {
            return WebSearchWriteResult(
                "密钥需至少 ${ApiKeyStore.MIN_KEY_LENGTH} 个可打印 ASCII 字符，本次未保存",
                false,
            )
        } catch (_: Exception) {
            log("web-search key write failed")
            return WebSearchWriteResult("密钥未能写入安全存储，本次未保存", false)
        }
        return WebSearchWriteResult("已保存搜索服务密钥；重启本地引擎后生效", true)
    }

    /**
     * Atomically keeps or replaces the canonical search address together with a
     * new API key (`GAP-44`).
     *
     * Validates document readability, expected base, current key usability, new
     * address, and new key BEFORE mutating any secret or file. When a prior key
     * exists, writes the new key to the opposite slot first, commits the updated
     * JSON atomically via `.tmp` + `renameTo` (rolling back the new slot on
     * failure), and only then reclaims the old slot.
     */
    @Synchronized
    fun commitAddressAndKey(
        rawAddress: String,
        rawKey: String,
        expectedBase: String?,
    ): WebSearchWriteResult {
        val currentRead = readInternal()
        if (currentRead == InternalRead.Unreadable) {
            return refusedUnreadable()
        }
        val currentBase = (currentRead as? InternalRead.Stored)?.settings?.baseUrl.orEmpty()
        val currentSlot = (currentRead as? InternalRead.Stored)?.credentialRef ?: ACCOUNT
        if (expectedBase == null || currentBase != expectedBase) {
            return WebSearchWriteResult("地址已变化，请确认当前地址后重新保存密钥", false)
        }

        val currentKeyState = keys.read(currentSlot)
        if (currentKeyState is ApiKeyState.Invalid || currentKeyState is ApiKeyState.Unreadable) {
            return WebSearchWriteResult("无法读取本机保存的搜索密钥，本次未覆盖", false)
        }
        val oppositeSlot = oppositeAccount(currentSlot)
        val oppositeKeyState = keys.read(oppositeSlot)
        if (currentRead == InternalRead.Absent &&
            (oppositeKeyState is ApiKeyState.Invalid || oppositeKeyState is ApiKeyState.Unreadable)
        ) {
            return WebSearchWriteResult("无法读取本机保存的搜索密钥，本次未覆盖", false)
        }

        val normalizedDraft = normalizeAddressDraft(rawAddress)
        if (normalizedDraft.isEmpty()) {
            return WebSearchWriteResult(INVALID_ADDRESS, false)
        }
        val canonical = IndependentSearchWebTools.canonicalBase(normalizedDraft)
            ?: return WebSearchWriteResult(INVALID_ADDRESS, false)

        val trimmedKey = rawKey.trim()
        if (!isUsableKey(trimmedKey)) {
            return WebSearchWriteResult(
                "密钥需至少 ${ApiKeyStore.MIN_KEY_LENGTH} 个可打印 ASCII 字符，本次未保存",
                false,
            )
        }

        val targetSlot = when {
            currentKeyState != ApiKeyState.Absent -> oppositeSlot
            oppositeKeyState != ApiKeyState.Absent -> currentSlot
            else -> ACCOUNT
        }

        try {
            keys.save(trimmedKey, targetSlot)
        } catch (_: IllegalArgumentException) {
            return WebSearchWriteResult(
                "密钥需至少 ${ApiKeyStore.MIN_KEY_LENGTH} 个可打印 ASCII 字符，本次未保存",
                false,
            )
        } catch (_: Exception) {
            log("web-search atomic key write failed")
            return WebSearchWriteResult("密钥未能写入安全存储，本次未保存", false)
        }

        if (!write(WebSearchSettings(WebSearchSettingsMode.SEARCH_API, canonical), targetSlot)) {
            runCatching { keys.clear(targetSlot) }
            return WebSearchWriteResult(NOT_SAVED, false)
        }

        if (currentSlot != targetSlot) {
            runCatching { keys.clear(currentSlot) }
        }
        return WebSearchWriteResult("已保存搜索服务地址 $canonical 与新密钥；重启本地引擎后生效", true)
    }

    /** Deletes both search key slots; the mode and base stay. */
    @Synchronized
    fun clearKey(): WebSearchWriteResult {
        val cleared = clearAllSlotsLocked()
        if (!cleared) {
            log("web-search key delete failed")
            return WebSearchWriteResult("密钥无法删除，本次没有改动", false)
        }
        return WebSearchWriteResult("已清除搜索服务密钥；重启本地引擎后网页搜索关闭", true)
    }

    /** Deletes both search key slots, then the document: the next start follows the model. */
    @Synchronized
    fun remove(): WebSearchWriteResult {
        if (!clearAllSlotsLocked()) {
            log("web-search key delete failed during removal")
            return WebSearchWriteResult("密钥无法删除，搜索服务保留，本次没有改动", false)
        }
        val deleted = try {
            !file.exists() || file.delete()
        } catch (_: Exception) {
            false
        }
        if (!deleted) {
            log("web-search document delete failed")
            return WebSearchWriteResult("密钥已删除，但配置文件无法删除", true)
        }
        cachedInternal = null
        return WebSearchWriteResult("已删除这个搜索服务；重启本地引擎后回到沿用模型服务", true)
    }

    private fun readInternal(): InternalRead {
        if (cacheReads) {
            cachedInternal?.let { return it }
        }
        val result = readInternalFromDisk()
        if (cacheReads) {
            cachedInternal = result
        }
        return result
    }

    private fun readInternalFromDisk(): InternalRead {
        if (!file.isFile) return InternalRead.Absent
        val root = try {
            JsonValue.parse(file.readText(Charsets.UTF_8)) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return unreadable()
        val fieldNames = root.members.keys
        if (!fieldNames.containsAll(REQUIRED_FIELDS) || !ALLOWED_FIELDS.containsAll(fieldNames)) {
            return unreadable()
        }
        if ((root["version"] as? JsonNumber)?.asLongOrNull() != VERSION) return unreadable()
        val mode = (root["mode"] as? JsonString)?.value?.let(WebSearchSettingsMode::fromWire)
            ?: return unreadable()
        val baseUrl = (root["baseUrl"] as? JsonString)?.value ?: return unreadable()
        if (baseUrl.isNotEmpty() && IndependentSearchWebTools.canonicalBase(baseUrl) != baseUrl) {
            return unreadable()
        }
        val credentialRef = if (FIELD_CREDENTIAL_REF in root.members) {
            val ref = (root[FIELD_CREDENTIAL_REF] as? JsonString)?.value ?: return unreadable()
            if (ref !in ALLOWED_ACCOUNTS) return unreadable()
            ref
        } else {
            ACCOUNT
        }
        return InternalRead.Stored(WebSearchSettings(mode, baseUrl), credentialRef)
    }

    private fun activeAccountLocked(): String = when (val current = readInternal()) {
        is InternalRead.Stored -> current.credentialRef
        InternalRead.Absent, InternalRead.Unreadable -> {
            if (keys.read(ACCOUNT) != ApiKeyState.Absent) ACCOUNT
            else if (keys.read(ALT_ACCOUNT) != ApiKeyState.Absent) ALT_ACCOUNT
            else ACCOUNT
        }
    }

    private fun clearAllSlotsLocked(): Boolean {
        for (slot in ALLOWED_ACCOUNTS) {
            try {
                keys.clear(slot)
            } catch (_: Exception) {
                return false
            }
        }
        return true
    }

    private fun write(settings: WebSearchSettings, credentialRef: String): Boolean {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            log("web-search document directory not writable")
            return false
        }
        val fields = linkedMapOf<String, JsonValue>(
            "version" to JsonNumber(VERSION.toString()),
            "mode" to JsonString(settings.mode.wire),
            "baseUrl" to JsonString(settings.baseUrl),
        )
        if (credentialRef != ACCOUNT) {
            fields[FIELD_CREDENTIAL_REF] = JsonString(credentialRef)
        }
        val text = JsonObject(fields).toJsonString()
        return try {
            val temporary = File(parent, file.name + ".tmp")
            temporary.writeText(text, Charsets.UTF_8)
            if (temporary.renameTo(file)) {
                cachedInternal = null
                true
            } else {
                temporary.delete()
                log("web-search document rename failed")
                false
            }
        } catch (_: IOException) {
            log("web-search document write failed")
            false
        }
    }

    private fun unreadable(): InternalRead {
        log("web-search document unreadable")
        return InternalRead.Unreadable
    }

    private fun refusedUnreadable(): WebSearchWriteResult =
        WebSearchWriteResult("现有网页搜索配置无法读取；请先删除这个搜索服务再重新配置，本次未保存", false)

    private fun oppositeAccount(slot: String): String =
        if (slot == ACCOUNT) ALT_ACCOUNT else ACCOUNT

    private fun isUsableKey(text: String): Boolean =
        text.length >= ApiKeyStore.MIN_KEY_LENGTH && text.all { it in '!'..'~' }

    companion object {
        const val TAG: String = "PDSHWebSearch"

        /** Primary independent key slot; never the model account. */
        const val ACCOUNT: String = "search.deepseek.api"

        /** Alternate key slot used for dual-slot atomic address+key replacement. */
        const val ALT_ACCOUNT: String = "search.deepseek.api.alt"

        const val FILE_NAME: String = "settings/web-search.v1.json"

        private const val VERSION: Long = 1L
        private const val FIELD_CREDENTIAL_REF: String = "credentialRef"
        private val REQUIRED_FIELDS: Set<String> = setOf("version", "mode", "baseUrl")
        private val ALLOWED_FIELDS: Set<String> = setOf("version", "mode", "baseUrl", FIELD_CREDENTIAL_REF)
        private val ALLOWED_ACCOUNTS: Set<String> = setOf(ACCOUNT, ALT_ACCOUNT)
        private const val NOT_SAVED: String = "网页搜索配置未能写入，本次未保存"
        private const val INVALID_ADDRESS: String =
            "地址无效：需要 https://域名/路径，不能带端口、账号、查询参数，也不能以 /search 或 /fetch 结尾；本次未保存"

        /** `spec/ui/v1/web-search-address-lifecycle.md`: trim whitespace and prepend `https://` if scheme absent. */
        fun normalizeAddressDraft(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return ""
            return if ("://" in trimmed) trimmed else "https://$trimmed"
        }

        private val installed = AtomicReference<WebSearchSettingsStore?>(null)

        /** Binds the process-wide store; idempotent like [ApiKeyStore.install]. */
        @Synchronized
        fun install(context: Context, keys: ApiKeyStore): WebSearchSettingsStore {
            installed.get()?.let { return it }
            val created = WebSearchSettingsStore(
                file = File(context.applicationContext.filesDir, FILE_NAME),
                keys = keys,
                cacheReads = true,
            )
            installed.set(created)
            return created
        }

        /** The installed store, or `null` before the composition root ran. */
        fun active(): WebSearchSettingsStore? = installed.get()
    }
}
