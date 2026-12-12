// SPDX-License-Identifier: MIT
// phone-dsh phone DSH — 测试连接 on 模型服务 › 语音识别 / 语音合成.

package com.phonedsh.probe.voice

import com.phonedsh.ui.UiStrings
import com.phonedsh.ui.page.ModelServiceKind
import com.phonedsh.ui.nav.PdshHostAction
import com.phonedsh.voice.UserTtsEndpoint
import com.phonedsh.voice.UserTtsTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

internal object VoiceServiceProbe {
    /** One human line: connected, the HTTP status, or the failure. */
    suspend fun run(action: PdshHostAction.TestVoiceService, storedKey: String?, languageId: String?): String {
        fun t(zh: String, en: String) = UiStrings.settingsNativeText(languageId, zh, en)
        val key = action.apiKey?.trim()?.ifEmpty { null } ?: storedKey.orEmpty()
        val base = action.baseUrl.trim().trimEnd('/')
        if (!(base.startsWith("https://") || base.startsWith("http://"))) return t("接口地址无效", "The API URL is not valid")
        return try {
            when (action.kind) {
                ModelServiceKind.TTS -> {
                    val endpoint = UserTtsEndpoint(base, key, action.model, action.voice)
                    val url = endpoint.speechUrl ?: return t("接口地址无效", "The API URL is not valid")
                    val bytes = UserTtsTransport.probeBytes(url, endpoint, "你好")
                    if (bytes > 0) t("连接正常，收到 $bytes 字节音频", "Connected: $bytes bytes of audio")
                    else t("连接成功但没有音频", "Connected, but no audio came back")
                }
                else -> withContext(Dispatchers.IO) {
                    val connection = URL("$base/models").openConnection() as HttpURLConnection
                    connection.connectTimeout = 15_000
                    connection.readTimeout = 15_000
                    if (key.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $key")
                    val status = try { connection.responseCode } finally { connection.disconnect() }
                    if (status == 200) t("连接正常", "Connected") else t("服务返回 $status", "The service answered $status")
                }
            }
        } catch (failure: Exception) {
            t("连接失败：", "Failed: ") + (failure.message ?: failure.javaClass.simpleName)
        }
    }
}
