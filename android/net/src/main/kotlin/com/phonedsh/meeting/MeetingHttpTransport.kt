// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.meeting:
// HTTP multipart & JSON transport seam for Whisper-compatible ASR upload and LLM summary generation.

package com.phonedsh.meeting

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

public class MeetingHttpException(
    public val statusCode: Int,
    message: String,
    public val bodyPreview: String = "",
) : IOException(message)

public data class MeetingHttpResponse(
    public val statusCode: Int,
    public val body: ByteArray,
    public val contentType: String? = null,
    public val responseHeaders: Map<String, String> = emptyMap(),
) {
    public fun headerIgnoreCase(name: String): String? =
        responseHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    override fun equals(other: Any?): Boolean =
        this === other ||
            (other is MeetingHttpResponse &&
                statusCode == other.statusCode &&
                body.contentEquals(other.body) &&
                contentType == other.contentType &&
                responseHeaders == other.responseHeaders)

    override fun hashCode(): Int {
        var result = statusCode
        result = 31 * result + body.contentHashCode()
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + responseHeaders.hashCode()
        return result
    }
}

public sealed interface MeetingMultipartPart {
    public val name: String

    public data class TextField(
        override val name: String,
        public val value: String,
    ) : MeetingMultipartPart

    public class FilePart(
        override val name: String,
        public val fileName: String,
        public val contentType: String,
        public val bytes: ByteArray,
    ) : MeetingMultipartPart
}

public interface MeetingHttpTransport {
    public suspend fun postMultipart(
        url: String,
        headers: Map<String, String>,
        parts: List<MeetingMultipartPart>,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 120_000,
    ): MeetingHttpResponse

    public suspend fun postJson(
        url: String,
        headers: Map<String, String>,
        jsonBody: ByteArray,
        connectTimeoutMs: Int = 15_000,
        readTimeoutMs: Int = 90_000,
    ): MeetingHttpResponse
}

/** Encodes RFC 7578 `multipart/form-data` bodies cleanly without extra dependencies. */
public object MultipartFormEncoder {
    public fun encode(parts: List<MeetingMultipartPart>, boundary: String): ByteArray {
        val out = ByteArrayOutputStream()
        val crlf = "\r\n".toByteArray(StandardCharsets.US_ASCII)
        val dashDash = "--".toByteArray(StandardCharsets.US_ASCII)
        val boundaryBytes = boundary.toByteArray(StandardCharsets.US_ASCII)

        for (part in parts) {
            out.write(dashDash)
            out.write(boundaryBytes)
            out.write(crlf)
            when (part) {
                is MeetingMultipartPart.TextField -> {
                    val safeName = sanitizeParam(part.name)
                    out.write("Content-Disposition: form-data; name=\"$safeName\"\r\n\r\n".toByteArray(StandardCharsets.UTF_8))
                    out.write(part.value.toByteArray(StandardCharsets.UTF_8))
                    out.write(crlf)
                }

                is MeetingMultipartPart.FilePart -> {
                    val safeName = sanitizeParam(part.name)
                    val safeFile = sanitizeParam(part.fileName)
                    out.write(
                        "Content-Disposition: form-data; name=\"$safeName\"; filename=\"$safeFile\"\r\n"
                            .toByteArray(StandardCharsets.UTF_8),
                    )
                    out.write("Content-Type: ${part.contentType}\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    out.write(part.bytes)
                    out.write(crlf)
                }
            }
        }
        out.write(dashDash)
        out.write(boundaryBytes)
        out.write(dashDash)
        out.write(crlf)
        return out.toByteArray()
    }

    private fun sanitizeParam(raw: String): String =
        raw.replace("\\", "_").replace("\"", "_").replace("\r", "").replace("\n", "")
}

/** Production `HttpURLConnection` transport for meeting ASR upload and summary calls. */
public class HttpUrlConnectionMeetingTransport : MeetingHttpTransport {
    override suspend fun postMultipart(
        url: String,
        headers: Map<String, String>,
        parts: List<MeetingMultipartPart>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): MeetingHttpResponse {
        val boundary = "pdsh-meeting-${UUID.randomUUID().toString().replace("-", "")}"
        val payload = MultipartFormEncoder.encode(parts, boundary)
        val allHeaders = LinkedHashMap<String, String>(headers.size + 1)
        allHeaders.putAll(headers)
        allHeaders["Content-Type"] = "multipart/form-data; boundary=$boundary"
        return executePost(url, allHeaders, payload, connectTimeoutMs, readTimeoutMs)
    }

    override suspend fun postJson(
        url: String,
        headers: Map<String, String>,
        jsonBody: ByteArray,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): MeetingHttpResponse {
        val allHeaders = LinkedHashMap<String, String>(headers.size + 1)
        allHeaders.putAll(headers)
        allHeaders["Content-Type"] = "application/json; charset=utf-8"
        return executePost(url, allHeaders, jsonBody, connectTimeoutMs, readTimeoutMs)
    }

    private suspend fun executePost(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): MeetingHttpResponse = withContext(Dispatchers.IO) {
        val conn = (URI.create(url).toURL().openConnection() as HttpURLConnection)
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.setFixedLengthStreamingMode(body.size)
            for ((k, v) in headers) {
                conn.setRequestProperty(k, v)
            }
            conn.outputStream.use { os ->
                os.write(body)
                os.flush()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            val flatHeaders = LinkedHashMap<String, String>()
            for ((k, values) in conn.headerFields) {
                if (k != null && !values.isNullOrEmpty()) {
                    flatHeaders[k] = values.joinToString(", ")
                }
            }
            MeetingHttpResponse(
                statusCode = code,
                body = bytes,
                contentType = conn.contentType,
                responseHeaders = flatHeaders,
            )
        } finally {
            conn.disconnect()
        }
    }
}
