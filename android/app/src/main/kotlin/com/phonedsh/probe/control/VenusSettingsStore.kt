// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — storage & probe behind 模型服务 › UI 操作 (iOS: VenusSettings).
// Non-secret fields live in SharedPreferences; the API key lives in Keystore-backed SecureStore.
// Backs Android's AccessibilityService UI control (`PhoneAgentMcpServer` + `VenusClient`).

package com.phonedsh.probe.control

import android.content.Context
import android.os.Build
import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.platform.SecureLookup
import com.phonedsh.platform.SecureStore
import com.phonedsh.platform.android.AndroidSecureStore
import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.page.UiOperationFacts
import com.phonedsh.venus.ResolvedVisionTarget
import com.phonedsh.venus.VenusClient
import com.phonedsh.venus.VenusConfiguration
import com.phonedsh.venus.VenusFailure
import com.phonedsh.venus.VisionSourceMode
import com.phonedsh.venus.VisionTargetResolver
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

internal data class UiOperationProbeResult(
    val ok: Boolean,
    val models: List<String>,
    val message: String,
)

internal class VenusSettingsStore(
    context: Context,
    private val secure: SecureStore = AndroidSecureStore(context.applicationContext),
    private val isServiceConnected: () -> Boolean = { AccessibilityPhoneControlService.current() != null },
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
) : VisionTargetResolver {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()

    fun loadConfiguration(): VenusConfiguration = synchronized(lock) {
        val baseUrl = prefs.getString(KEY_BASE_URL, null).orEmpty()
        val model = prefs.getString(KEY_MODEL, null)?.takeIf { it.isNotBlank() } ?: VenusConfiguration.DEFAULT_MODEL
        VenusConfiguration(
            baseUrl = baseUrl,
            model = model,
            sourceMode = VisionSourceMode.CUSTOM_SERVICE,
        )
    }

    suspend fun apiKey(): String? = when (val lookup = runCatching { secure.get(ACCOUNT_KEY) }.getOrNull()) {
        is SecureLookup.Found -> try {
            String(lookup.value, Charsets.UTF_8).trim().ifEmpty { null }
        } finally {
            lookup.value.fill(0)
        }
        else -> null
    }

    fun isConfigured(): Boolean {
        val cfg = loadConfiguration()
        val validEndpoint = runCatching { cfg.endpoint("models") }.isSuccess
        if (!validEndpoint) return false
        return runBlocking { apiKey() != null }
    }

    suspend fun facts(availableModels: List<String> = emptyList()): UiOperationFacts {
        val cfg = loadConfiguration()
        return UiOperationFacts(
            baseUrl = cfg.baseUrl,
            model = cfg.model,
            hasKey = apiKey() != null,
            availableModels = availableModels,
            accessibilityEnabled = isServiceConnected(),
            apiSupported = sdkIntProvider() >= Build.VERSION_CODES.R,
        )
    }

    /**
     * Validates and persists UI-Venus settings.
     * - [clearKey] deletes the stored key without requiring a valid URL.
     * - Changing [baseUrl] requires entering a key so a previous host's key is never sent to a new host.
     */
    suspend fun save(baseUrl: String, model: String, apiKey: String?, clearKey: Boolean) {
        if (clearKey) {
            secure.delete(ACCOUNT_KEY)
            return
        }
        val cleanUrl = baseUrl.trim()
        val cleanModel = model.trim().ifEmpty { VenusConfiguration.DEFAULT_MODEL }
        val config = VenusConfiguration(
            baseUrl = cleanUrl,
            model = cleanModel,
            sourceMode = VisionSourceMode.CUSTOM_SERVICE,
        )
        // Enforce HTTPS, no userinfo/query/fragment, valid model ID.
        config.endpoint("models")

        val prior = loadConfiguration()
        val trimmedKey = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        if (prior.baseUrl.isNotEmpty() && prior.baseUrl != cleanUrl && trimmedKey == null) {
            throw VenusFailure("venus_key", "更换接口需要重新填写该服务的密钥")
        }
        if (trimmedKey != null) {
            validateKey(trimmedKey)
            val bytes = trimmedKey.toByteArray(Charsets.UTF_8)
            try {
                secure.put(ACCOUNT_KEY, bytes)
            } finally {
                bytes.fill(0)
            }
        }
        synchronized(lock) {
            prefs.edit()
                .putString(KEY_BASE_URL, cleanUrl)
                .putString(KEY_MODEL, cleanModel)
                .apply()
        }
    }

    override fun resolve(overrideModel: String?): ResolvedVisionTarget {
        val cfg = loadConfiguration()
        val effectiveModel = overrideModel?.trim()?.takeIf { it.isNotEmpty() } ?: cfg.model
        val validated = cfg.copy(model = effectiveModel)
        // Validates HTTPS base URL & model name; throws VenusFailure if invalid.
        validated.endpoint("models")
        val key = runBlocking { apiKey() }
            ?: throw VenusFailure("venus_key", "尚未配置 UI 操作视觉模型密钥")
        return ResolvedVisionTarget(
            sourceMode = VisionSourceMode.CUSTOM_SERVICE,
            baseUrl = URI(validated.baseUrl.trim()),
            model = validated.model.trim(),
            apiKey = key,
        )
    }

    /** Saves valid configuration and probes `GET <base>/models` (matching iOS VisionSettingsPage). */
    suspend fun saveAndProbeModels(
        baseUrl: String,
        model: String,
        apiKey: String?,
        languageId: String?,
    ): UiOperationProbeResult {
        fun t(zh: String, en: String) = UiStrings.settingsNativeText(languageId, zh, en)
        return try {
            save(baseUrl, model, apiKey, clearKey = false)
            val cfg = loadConfiguration()
            val modelsUri = cfg.endpoint("models")
            val resolvedKey = apiKey()
                ?: return UiOperationProbeResult(false, emptyList(), t("尚未配置 UI 操作视觉模型密钥", "No API key saved for UI actions"))
            val found = fetchModels(modelsUri, resolvedKey)
            val hasSelected = found.contains(cfg.model)
            val msg = if (hasSelected) {
                t("连接正常，${found.size} 个模型", "Connected, ${found.size} models")
            } else {
                t("服务里没有所选模型", "The service does not list the selected model")
            }
            UiOperationProbeResult(ok = hasSelected, models = found, message = msg)
        } catch (failure: VenusFailure) {
            UiOperationProbeResult(false, emptyList(), failure.message ?: t("配置无效", "Invalid configuration"))
        } catch (failure: Exception) {
            UiOperationProbeResult(
                false,
                emptyList(),
                t("连接失败：", "Failed: ") + (failure.message ?: failure.javaClass.simpleName),
            )
        }
    }

    private suspend fun fetchModels(uri: URI, apiKey: String): List<String> = withContext(Dispatchers.IO) {
        val connection = uri.toURL().openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $apiKey")
            val status = connection.responseCode
            if (status != 200) {
                throw VenusFailure("venus_http_$status", "视觉服务返回 HTTP $status")
            }
            val body = connection.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    if (out.size() + read > VenusClient.MAX_RESPONSE_BODY_BYTES) {
                        throw VenusFailure("venus_response_limit", "视觉服务模型列表响应超过上限")
                    }
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            parseModelIds(String(body, Charsets.UTF_8))
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val PREFS: String = "pdsh_ui_venus_settings"
        const val KEY_BASE_URL: String = "venus_base_url"
        const val KEY_MODEL: String = "venus_model"
        const val ACCOUNT_KEY: String = "ui.venus.api-key"
        private const val MAX_KEY_BYTES: Int = 4096

        @Volatile
        private var instance: VenusSettingsStore? = null

        fun get(context: Context): VenusSettingsStore = instance ?: synchronized(this) {
            instance ?: VenusSettingsStore(context.applicationContext).also { instance = it }
        }

        internal fun validateKey(key: String) {
            val bytes = key.toByteArray(Charsets.UTF_8)
            if (key.isEmpty() || bytes.size > MAX_KEY_BYTES || key.any { it.isWhitespace() || it == '\n' || it == '\r' }) {
                throw VenusFailure("venus_key", "UI 操作视觉模型密钥格式无效")
            }
        }

        internal fun parseModelIds(rawJson: String): List<String> {
            val obj = runCatching { JsonValue.parse(rawJson) as? JsonObject }.getOrNull()
                ?: throw VenusFailure("venus_json", "视觉服务返回格式无效")
            val data = (obj["data"] as? JsonArray)?.values ?: emptyList()
            return data.mapNotNull { entry ->
                val id = ((entry as? JsonObject)?.get("id") as? JsonString)?.value?.trim()
                id?.takeIf { it.isNotEmpty() }
            }.distinct()
        }
    }
}
