// SPDX-License-Identifier: MIT
package com.phonedsh.probe.metalio

import android.annotation.SuppressLint
import android.content.Context
import android.util.Base64
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.phonedsh.bot.metalio.MetalioSdkHeaders
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

data class FirmwareBuilderPack(
    val project: String,
    val target: String,
    val toolchain: String,
    val bytes: Long,
    val referenceImageSha256: String,
    val imageName: String,
    val sourcesRoot: String?,
)

data class FirmwareBuilderUiState(
    val pack: FirmwareBuilderPack? = null,
    val packError: String? = null,
    val running: Boolean = false,
    val stage: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val result: String = "",
    val error: String = "",
    val seconds: Double = 0.0,
    val log: List<String> = emptyList(),
)

data class BuiltMetalioApp(
    val elfData: ByteArray,
    val iconXzic: ByteArray,
    val elfSha256: String,
    val compileMs: Int,
    val linkMs: Int,
    val totalMs: Int,
)

sealed interface MetalioAppBuildOutcome {
    data class Success(val app: BuiltMetalioApp) : MetalioAppBuildOutcome
    data object Busy : MetalioAppBuildOutcome
    data class Failure(val code: String, val message: String) : MetalioAppBuildOutcome
}

/**
 * On-Android offline Metalio E-Ink 4 Plus (ESP32-S31, RISC-V `ilp32f` `ET_DYN`) ELF C compiler/linker
 * using the shared `examples/probe-app/FirmwareBuilder` WebAssembly LLVM toolchain inside a hidden
 * Chromium `WebView` (`https://pdsh-fwb.localhost/`). DEBUG builds only.
 *
 * The staged pack is packaged as a single uncompressed `assets/firmware-builder.zip`
 * (so AGP never rewrites `.gz` filenames) and extracted once into `cacheDir/firmware-builder/`.
 */
class AndroidFirmwareBuilder(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val buildMutex = Mutex()
    private val cacheLock = Any()

    private val _state = MutableStateFlow(FirmwareBuilderUiState())
    val state: StateFlow<FirmwareBuilderUiState> = _state.asStateFlow()

    @Volatile private var extractedRoot: File? = null
    @Volatile private var cachedPack: FirmwareBuilderPack? = null
    @Volatile private var cachedMetalioSdkHeaders: Map<String, String>? = null

    /**
     * Reads `app_api.h`, `app_util.h`, and `decimal.h` directly from the packaged single-source
     * `metalio-sdk.js` asset (without unpacking the rest of the LLVM WASI toolchain).
     * Returns an empty map in builds without `assets/firmware-builder.zip`.
     */
    fun readMetalioSdkHeaders(): Map<String, String> {
        cachedMetalioSdkHeaders?.let { return it }
        synchronized(cacheLock) {
            cachedMetalioSdkHeaders?.let { return it }
            val jsText = runCatching {
                val extracted = extractedRoot?.let { File(File(it, "code"), "metalio-sdk.js") }
                if (extracted != null && extracted.isFile) {
                    extracted.readText(Charsets.UTF_8)
                } else {
                    appContext.assets.open(ASSET_ZIP).use { raw ->
                        ZipInputStream(raw).use { zis ->
                            var found: String? = null
                            while (true) {
                                val entry = zis.nextEntry ?: break
                                if (!entry.isDirectory &&
                                    (entry.name == "code/metalio-sdk.js" ||
                                        entry.name == "metalio-sdk.js" ||
                                        entry.name.endsWith("/metalio-sdk.js"))
                                ) {
                                    found = zis.readBytes().toString(Charsets.UTF_8)
                                    break
                                }
                            }
                            found
                        }
                    }
                }
            }.getOrNull() ?: return emptyMap()
            val parsed = runCatching {
                MetalioSdkHeaders.parseFromJs(jsText)
            }.getOrDefault(emptyMap())
            if (parsed.isNotEmpty()) {
                cachedMetalioSdkHeaders = parsed
            }
            return parsed
        }
    }

    /** Checks whether `assets/firmware-builder.zip` is packaged in this build. */
    fun hasPackAsset(): Boolean = runCatching {
        appContext.assets.open(ASSET_ZIP).use { true }
    }.getOrDefault(false)

    /** Ensures `assets/firmware-builder.zip` is extracted and returns the validated pack metadata. */
    suspend fun loadPack(): Result<FirmwareBuilderPack> = withContext(Dispatchers.IO) {
        cachedPack?.let { return@withContext Result.success(it) }
        val result = runCatching {
            val root = ensureExtracted()
            val pack = parseAndValidatePack(root)
            cachedPack = pack
            _state.value = _state.value.copy(pack = pack, packError = null)
            pack
        }
        result.onFailure { err ->
            _state.value = _state.value.copy(packError = err.message ?: "未找到固件构建包")
        }
        result
    }

    private fun ensureExtracted(): File {
        extractedRoot?.let { existing ->
            if (File(existing, "artifacts/manifest.json").isFile && File(existing, "code/builder.html").isFile) {
                return existing
            }
        }
        val destDir = File(appContext.cacheDir, "firmware-builder")
        val markerFile = File(destDir, ".extracted-manifest-sha")
        val assetManifestSha = readManifestShaFromAssetZip()
            ?: throw MetalioTransferException("应用里没有固件构建资源（assets/$ASSET_ZIP 缺失）")
        if (markerFile.isFile && markerFile.readText(Charsets.UTF_8).trim() == assetManifestSha &&
            File(destDir, "artifacts/manifest.json").isFile &&
            File(destDir, "code/builder.html").isFile
        ) {
            extractedRoot = destDir
            return destDir
        }
        if (destDir.exists()) destDir.deleteRecursively()
        destDir.mkdirs()

        appContext.assets.open(ASSET_ZIP).use { raw ->
            ZipInputStream(raw).use { zis ->
                val canonicalDest = destDir.canonicalPath + File.separator
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory) {
                        val outFile = File(destDir, entry.name)
                        if (!outFile.canonicalPath.startsWith(canonicalDest)) {
                            throw MetalioTransferException("非法固件包路径：${entry.name}")
                        }
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out -> zis.copyTo(out, bufferSize = 64 * 1024) }
                    }
                    zis.closeEntry()
                }
            }
        }
        markerFile.writeText(assetManifestSha, Charsets.UTF_8)
        extractedRoot = destDir
        return destDir
    }

    private fun readManifestShaFromAssetZip(): String? = runCatching {
        appContext.assets.open(ASSET_ZIP).use { raw ->
            ZipInputStream(raw).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (entry.name == "artifacts/manifest.json") {
                        val bytes = zis.readBytes()
                        return@runCatching toHex(
                            MessageDigest.getInstance("SHA-256").digest(bytes),
                        )
                    }
                    zis.closeEntry()
                }
                null
            }
        }
    }.getOrNull()

    private fun parseAndValidatePack(root: File): FirmwareBuilderPack {
        val artifactsDir = File(root, "artifacts")
        val manifestFile = File(artifactsDir, "manifest.json")
        if (!manifestFile.isFile) {
            throw MetalioTransferException("未安装工具链和 SDK 包（manifest.json 缺失）")
        }
        val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val files = manifest.optJSONObject("files")
            ?: throw MetalioTransferException("manifest.json 缺少 files 字段")
        val isLlvm = files.has("llvm.wasm") || files.has("llvm.wasm.gz")
        if (!isLlvm && !files.has("cc1.wasm") && !files.has("cc1plus.wasm")) {
            throw MetalioTransferException("工具链包缺少编译器（llvm.wasm / cc1.wasm / cc1plus.wasm）")
        }
        var totalBytes = 0L
        val keys = files.keys()
        while (keys.hasNext()) {
            val name = keys.next()
            val expected = files.optJSONObject(name)?.optLong("bytes", -1L) ?: -1L
            val actualFile = File(artifactsDir, name)
            if (!actualFile.isFile || actualFile.length() != expected) {
                throw MetalioTransferException("包文件缺失或大小不符：$name")
            }
            totalBytes += actualFile.length()
        }
        val refSha = manifest.optJSONObject("reference")?.optString("image_sha256", "").orEmpty()
        val rawRoot = manifest.optString("sources_root", "").takeIf { it.startsWith("/") && it.length > 1 }
            ?.trimEnd('/')
        val imageName = safeImageName(manifest.optString("image", ""))
        return FirmwareBuilderPack(
            project = manifest.optString("project", ""),
            target = manifest.optString("target", ""),
            toolchain = manifest.optString("toolchain", ""),
            bytes = totalBytes,
            referenceImageSha256 = refSha,
            imageName = imageName,
            sourcesRoot = rawRoot,
        )
    }

    /**
     * Compiles and links a freestanding Metalio E-Ink 4 Plus (ESP32-S31, RISC-V `ilp32f`, `ET_DYN`)
     * ELF app offline using the shared `llvm.wasm.gz` module in `FirmwareBuilder/metalio-elf.js`.
     */
    suspend fun buildMetalioApp(source: String?, iconPbm: String? = null): MetalioAppBuildOutcome {
        if (!buildMutex.tryLock()) {
            return MetalioAppBuildOutcome.Busy
        }
        val startedMs = System.currentTimeMillis()
        _state.value = _state.value.copy(
            running = true,
            stage = "compile",
            done = 0,
            total = 1,
            result = "",
            error = "",
            log = emptyList(),
        )
        try {
            loadPack().getOrElse { err ->
                val msg = err.message ?: "未找到固件构建包"
                _state.value = _state.value.copy(running = false, stage = "failed", error = msg, result = "失败：$msg")
                return MetalioAppBuildOutcome.Failure("build_failed", msg)
            }
            val root = ensureExtracted()
            val options = JSONObject()
            if (!source.isNullOrBlank()) options.put("source", source)
            if (!iconPbm.isNullOrBlank()) options.put("iconPbm", iconPbm)
            val reply = runInHiddenWebViewScript(root, "window.fwbBuildMetalioApp($options); true;")
            val encoded = reply.optString("imageBase64", "")
            if (encoded.isEmpty()) throw MetalioTransferException("编译器未返回 Metalio ELF 产物")
            val elfData = Base64.decode(encoded, Base64.DEFAULT)
            val iconEnc = reply.optString("iconBase64", "")
            val iconXzic = if (iconEnc.isNotEmpty()) Base64.decode(iconEnc, Base64.DEFAULT) else ByteArray(0)
            val report = reply.optJSONObject("report") ?: JSONObject()
            val digest = toHex(MessageDigest.getInstance("SHA-256").digest(elfData))
            val claimed = report.optString("elfSha256", "")
            if (claimed.isNotEmpty() && claimed != digest) {
                throw MetalioTransferException("Metalio ELF 摘要校验不一致")
            }
            val totalMs = (System.currentTimeMillis() - startedMs).toInt()
            val built = BuiltMetalioApp(
                elfData = elfData,
                iconXzic = iconXzic,
                elfSha256 = digest,
                compileMs = report.optInt("compileMs", 0),
                linkMs = report.optInt("linkMs", 0),
                totalMs = report.optInt("totalMs", totalMs),
            )
            _state.value = _state.value.copy(
                running = false,
                stage = "done",
                seconds = totalMs / 1000.0,
                result = "Metalio 应用已编译：${elfData.size} 字节",
                error = "",
            )
            return MetalioAppBuildOutcome.Success(built)
        } catch (err: Throwable) {
            val msg = err.message ?: err.toString()
            _state.value = _state.value.copy(
                running = false,
                stage = "failed",
                seconds = (System.currentTimeMillis() - startedMs) / 1000.0,
                error = msg,
                result = "失败：$msg",
            )
            return MetalioAppBuildOutcome.Failure("build_failed", msg)
        } finally {
            buildMutex.unlock()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun runInHiddenWebViewScript(
        root: File,
        startScript: String,
    ): JSONObject {
        val loaded = CompletableDeferred<Unit>()
        val done = CompletableDeferred<JSONObject>()
        var webView: WebView? = null

        val bridge = object {
            @JavascriptInterface
            fun postMessage(rawJson: String) {
                val msg = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
                when (msg.optString("type")) {
                    "loaded" -> loaded.complete(Unit)
                    "log" -> {
                        val line = msg.optString("message", "")
                        if (line.isNotEmpty()) {
                            _state.value = _state.value.copy(log = _state.value.log + line)
                        }
                    }
                    "progress" -> {
                        _state.value = _state.value.copy(
                            stage = msg.optString("stage", _state.value.stage),
                            done = msg.optInt("done", _state.value.done),
                            total = msg.optInt("total", _state.value.total),
                        )
                    }
                    "done" -> done.complete(msg)
                    "error" -> {
                        val text = msg.optString("message", "build failed")
                        done.completeExceptionally(MetalioTransferException(text))
                    }
                }
            }
        }

        try {
            withContext(Dispatchers.Main) {
                val view = WebView(appContext)
                webView = view
                view.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowFileAccess = false
                    allowContentAccess = false
                }
                view.addJavascriptInterface(bridge, JS_BRIDGE_NAME)
                view.webChromeClient = object : WebChromeClient() {
                    override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                        val text = consoleMessage?.message().orEmpty()
                        if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR && text.isNotEmpty()) {
                            _state.value = _state.value.copy(log = _state.value.log + "[console] $text")
                        }
                        return true
                    }
                }
                view.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val uri = request?.url ?: return null
                        if (!"https".equals(uri.scheme, ignoreCase = true) || uri.host != LOCAL_HOST) {
                            return null
                        }
                        val path = uri.path.orEmpty()
                        val file = resolveSafeLocalFile(root, path) ?: return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            404,
                            "Not Found",
                            mapOf("Cache-Control" to "no-store"),
                            ByteArrayInputStream(ByteArray(0)),
                        )
                        if (!file.isFile) {
                            return WebResourceResponse(
                                "text/plain",
                                "utf-8",
                                404,
                                "Not Found",
                                mapOf("Cache-Control" to "no-store"),
                                ByteArrayInputStream(ByteArray(0)),
                            )
                        }
                        val mime = contentTypeFor(file.name)
                        val headers = linkedMapOf(
                            "Cache-Control" to "no-store",
                            "Access-Control-Allow-Origin" to "https://$LOCAL_HOST",
                        )
                        if (path == "/builder.html") {
                            val html = file.readText(Charsets.UTF_8)
                            val injected = html.replace(
                                "<meta charset=\"utf-8\">",
                                "<meta charset=\"utf-8\">$ANDROID_SHIM_SCRIPT",
                            )
                            val bytes = injected.toByteArray(Charsets.UTF_8)
                            headers["Content-Length"] = bytes.size.toString()
                            return WebResourceResponse(
                                mime,
                                "utf-8",
                                200,
                                "OK",
                                headers,
                                ByteArrayInputStream(bytes),
                            )
                        }
                        headers["Content-Length"] = file.length().toString()
                        val encoding = if (mime.startsWith("text/") || mime == "application/json") "utf-8" else null
                        return WebResourceResponse(
                            mime,
                            encoding,
                            200,
                            "OK",
                            headers,
                            FileInputStream(file),
                        )
                    }
                }
                view.loadUrl("https://$LOCAL_HOST/builder.html")
            }

            withTimeout(20_000L) { loaded.await() }

            withContext(Dispatchers.Main) {
                webView?.evaluateJavascript(startScript, null)
            }

            return withTimeout(180_000L) { done.await() }
        } finally {
            withContext(Dispatchers.Main) {
                runCatching {
                    webView?.removeJavascriptInterface(JS_BRIDGE_NAME)
                    webView?.stopLoading()
                    webView?.loadUrl("about:blank")
                    webView?.destroy()
                }
                webView = null
            }
        }
    }

    companion object {
        const val ASSET_ZIP: String = "firmware-builder.zip"
        private const val LOCAL_HOST: String = "pdsh-fwb.localhost"
        private const val JS_BRIDGE_NAME: String = "_pdshFwbAndroid"

        private const val ANDROID_SHIM_SCRIPT: String =
            "<script>if(!window.webkit&&window.$JS_BRIDGE_NAME){" +
                "window.webkit={messageHandlers:{fwb:{postMessage:function(m){window.$JS_BRIDGE_NAME.postMessage(JSON.stringify(m));}}}};" +
                "}</script>"

        fun safeImageName(name: String?): String {
            if (name.isNullOrEmpty() || !name.endsWith(".bin") || name.startsWith(".")) return "firmware.bin"
            val valid = name.all { it.isLetterOrDigit() || it in "._-" }
            return if (valid) name else "firmware.bin"
        }

        internal fun resolveSafeLocalFile(root: File, path: String): File? {
            val parts = path.split('/').filter { it.isNotEmpty() }
            val (dirName, fileName) = when {
                parts.size == 1 -> "code" to parts[0]
                parts.size == 2 && parts[0] == "artifacts" -> "artifacts" to parts[1]
                else -> return null
            }
            if (fileName.startsWith(".")) return null
            if (!fileName.all { it.isLetterOrDigit() || it in "._-" }) return null
            return File(File(root, dirName), fileName)
        }

        internal fun contentTypeFor(name: String): String = when {
            name.endsWith(".html") -> "text/html"
            name.endsWith(".js") -> "text/javascript"
            name.endsWith(".wasm") -> "application/wasm"
            name.endsWith(".gz") -> "application/gzip"
            name.endsWith(".json") -> "application/json"
            else -> "application/octet-stream"
        }

        internal fun toHex(bytes: ByteArray): String {
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        private const val HEX_CHARS: String = "0123456789abcdef"
    }
}
