// phone-dsh — :net / com.phonedsh.adb: DEBUG-only local ADB telemetry sink.
// SPDX-License-Identifier: MIT
//
// Disabled by default (Release builds and :net unit tests never enable it).
// When disabled, [record] is an immediate zero-cost no-op with zero network
// activity and zero background thread creation.
//
// When enabled by :app under `BuildConfig.DEBUG`, every event is stored in a
// synchronized 80-item in-memory ring buffer (also consumed by the debug issue
// reporter overlay) and posted fire-and-forget as JSON to `$origin/ingest` on a
// dedicated single-thread daemon executor, swallowing all errors silently.

package com.phonedsh.adb

import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

public object AdbTelemetry {
    /** Empty by default so builds never send telemetry to a hardcoded LAN endpoint unless explicitly configured. */
    public const val DEFAULT_COLLECTOR_ORIGIN: String = ""

    private const val RING_CAPACITY: Int = 80
    private const val QUEUE_CAPACITY: Int = 128
    private const val CONNECT_TIMEOUT_MS: Int = 1_500
    private const val READ_TIMEOUT_MS: Int = 1_500
    private const val MAX_SANITIZE_DEPTH: Int = 4
    private const val MAX_COLLECTION_ITEMS: Int = 64
    private const val MAX_STRING_CHARS: Int = 4_096

    private val RESERVED_KEYS: Set<String> = setOf("event", "platform", "device", "ts_ms")

    private val stateLock = Any()
    private val ringLock = Any()

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var origin: String? = null

    @Volatile
    private var deviceLabel: String = ""

    private val ring: ArrayDeque<Map<String, Any?>> = ArrayDeque(RING_CAPACITY)

    @Volatile
    private var executor: ExecutorService? = null

    public fun resolveConfiguredOrigin(): String? {
        val candidates = listOf(
            runCatching { System.getProperty("pdsh.telemetry.url") }.getOrNull(),
            runCatching { System.getProperty("pdsh.telemetry.origin") }.getOrNull(),
            runCatching { System.getenv("PDSH_TELEMETRY_URL") }.getOrNull(),
            runCatching { System.getenv("PDSH_TELEMETRY_ORIGIN") }.getOrNull(),
        )
        for (raw in candidates) {
            val normalized = raw?.trim()?.trimEnd('/').orEmpty()
            if (normalized.isNotEmpty()) return normalized
        }
        return null
    }

    public fun setCollectorOrigin(collectorOrigin: String?) {
        val normalized = collectorOrigin?.trim()?.trimEnd('/').orEmpty()
        synchronized(stateLock) {
            if (normalized.isEmpty()) {
                this.origin = null
                this.enabled = false
            } else {
                this.origin = normalized
                this.enabled = true
            }
        }
    }

    public fun enable(collectorOrigin: String = DEFAULT_COLLECTOR_ORIGIN, deviceLabel: String = "") {
        val normalized = collectorOrigin.trim().trimEnd('/').ifEmpty { resolveConfiguredOrigin().orEmpty() }
        synchronized(stateLock) {
            this.deviceLabel = deviceLabel.trim()
            if (normalized.isEmpty()) {
                this.origin = null
                this.enabled = false
            } else {
                this.origin = normalized
                this.enabled = true
            }
        }
    }

    public fun disable() {
        synchronized(stateLock) {
            this.enabled = false
            this.origin = null
        }
    }

    public fun isEnabled(): Boolean = enabled

    public fun collectorOrigin(): String? = if (enabled) origin else null

    public fun record(event: String, fields: Map<String, Any?> = emptyMap()) {
        if (!enabled) return
        val targetOrigin: String
        val currentDevice: String
        synchronized(stateLock) {
            if (!enabled) return
            targetOrigin = origin ?: return
            currentDevice = deviceLabel
        }

        val payload = LinkedHashMap<String, Any?>(fields.size + 5)
        payload["app_id"] = "phone-dsh"
        payload["event"] = event
        payload["platform"] = "android"
        payload["device"] = currentDevice
        payload["ts_ms"] = System.currentTimeMillis()
        for ((key, value) in fields) {
            if (key in RESERVED_KEYS) continue
            payload[key] = sanitize(value, depth = 0)
        }

        synchronized(ringLock) {
            if (ring.size >= RING_CAPACITY) {
                ring.removeFirst()
            }
            ring.addLast(payload)
        }

        val body = try {
            encodeJson(payload).toByteArray(Charsets.UTF_8)
        } catch (_: Throwable) {
            return
        }

        try {
            ensureExecutor().execute { postJson(targetOrigin, body) }
        } catch (_: Throwable) {
            // Swallow executor rejections silently.
        }
    }

    public fun recentEventsSnapshot(): List<Map<String, Any?>> = synchronized(ringLock) {
        ring.toList()
    }

    public fun preview(text: String, maxChars: Int = 300): String {
        if (maxChars <= 0 || text.isEmpty()) return ""
        if (text.length <= maxChars) return text
        return text.substring(0, maxChars) + "…"
    }

    private fun ensureExecutor(): ExecutorService {
        executor?.let { return it }
        return synchronized(stateLock) {
            executor ?: ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(QUEUE_CAPACITY),
                ThreadFactory { runnable ->
                    Thread(runnable, "pdsh-adb-telemetry").apply {
                        isDaemon = true
                    }
                },
                ThreadPoolExecutor.DiscardOldestPolicy(),
            ).also { executor = it }
        }
    }

    private fun postJson(targetOrigin: String, body: ByteArray) {
        if (targetOrigin.isBlank()) return
        var connection: HttpURLConnection? = null
        try {
            val url = URL("$targetOrigin/ingest")
            if (url.protocol !in setOf("http", "https") || url.host.isNullOrBlank()) return
            connection = (url.openConnection() as? HttpURLConnection) ?: return
            connection.requestMethod = "POST"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.doOutput = true
            connection.useCaches = false
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { out ->
                out.write(body)
                out.flush()
            }
            val code = connection.responseCode
            val stream = if (code in 200..399) connection.inputStream else connection.errorStream
            stream?.use { input ->
                val discard = ByteArray(256)
                while (input.read(discard) != -1) {
                    // Drain silently so the socket closes cleanly.
                }
            }
        } catch (_: Throwable) {
            // Swallow all network/IO errors silently.
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun sanitize(value: Any?, depth: Int): Any? = when (value) {
        null -> null
        is Boolean -> value
        is Int -> value
        is Long -> value
        is Short -> value.toInt()
        is Byte -> value.toInt()
        is Double -> if (value.isFinite()) value else value.toString()
        is Float -> if (value.isFinite()) value.toDouble() else value.toString()
        is Number -> {
            val d = value.toDouble()
            if (d.isFinite()) value else d.toString()
        }
        is String -> if (value.length <= MAX_STRING_CHARS) value else preview(value, MAX_STRING_CHARS)
        is Map<*, *> -> {
            if (depth >= MAX_SANITIZE_DEPTH) {
                preview(value.toString(), 500)
            } else {
                val out = LinkedHashMap<String, Any?>(minOf(value.size, MAX_COLLECTION_ITEMS))
                var count = 0
                for ((k, v) in value) {
                    if (count >= MAX_COLLECTION_ITEMS) break
                    out[k?.toString() ?: "null"] = sanitize(v, depth + 1)
                    count++
                }
                out
            }
        }
        is Iterable<*> -> {
            if (depth >= MAX_SANITIZE_DEPTH) {
                preview(value.toString(), 500)
            } else {
                val out = ArrayList<Any?>()
                var count = 0
                for (item in value) {
                    if (count >= MAX_COLLECTION_ITEMS) break
                    out.add(sanitize(item, depth + 1))
                    count++
                }
                out
            }
        }
        is Array<*> -> {
            if (depth >= MAX_SANITIZE_DEPTH) {
                preview(value.contentToString(), 500)
            } else {
                val limit = minOf(value.size, MAX_COLLECTION_ITEMS)
                val out = ArrayList<Any?>(limit)
                for (i in 0 until limit) {
                    out.add(sanitize(value[i], depth + 1))
                }
                out
            }
        }
        else -> preview(value.toString(), MAX_STRING_CHARS)
    }

    private fun encodeJson(value: Any?): String {
        val sb = StringBuilder(256)
        appendJson(sb, value)
        return sb.toString()
    }

    private fun appendJson(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (value) "true" else "false")
            is Int, is Long, is Short, is Byte -> sb.append(value.toString())
            is Double -> if (value.isFinite()) sb.append(value.toString()) else sb.append("null")
            is Float -> if (value.isFinite()) sb.append(value.toString()) else sb.append("null")
            is Number -> {
                val d = value.toDouble()
                if (d.isFinite()) sb.append(value.toString()) else sb.append("null")
            }
            is String -> appendJsonString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendJsonString(sb, k?.toString() ?: "null")
                    sb.append(':')
                    appendJson(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendJson(sb, item)
                }
                sb.append(']')
            }
            else -> appendJsonString(sb, value.toString())
        }
    }

    private fun appendJsonString(sb: StringBuilder, text: String) {
        sb.append('"')
        for (i in 0 until text.length) {
            when (val ch = text[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    val code = ch.code
                    if (code < 0x20) {
                        sb.append("\\u")
                        val hex = code.toString(16).padStart(4, '0')
                        sb.append(hex)
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }
}
