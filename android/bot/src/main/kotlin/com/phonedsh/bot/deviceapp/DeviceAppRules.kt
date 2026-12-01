// SPDX-License-Identifier: MIT
package com.phonedsh.bot.deviceapp

import java.security.MessageDigest

/** Link tool names of `device-app-v1` (`spec/device/v1/device-app.md` §5). */
public object DeviceAppTools {
    public const val INFO: String = "app.info"
    public const val BEGIN: String = "app.begin"
    public const val PUT: String = "app.put"
    public const val ABORT: String = "app.abort"
    public const val COMMIT: String = "app.commit"
    public const val RUN: String = "app.run"
    public const val STOP: String = "app.stop"
    public const val REMOVE: String = "app.remove"

    /** §7: agent-origin `ble_link_call` of any of these is refused before journal and radio. */
    public val hostOnly: Set<String> = setOf(BEGIN, PUT, ABORT, COMMIT, RUN, STOP, REMOVE)

    /** All eight tools of §5 (`hostOnly` plus `app.info`). */
    public val all: Set<String> = hostOnly + INFO

    /** Staging tools only; `app.commit` is never pruned. */
    public val staging: Set<String> = setOf(BEGIN, PUT, ABORT)
}

/**
 * Name, path, title, manifest, limits and digest rules of
 * `spec/device/v1/device-app.md` (§2-§4). Pure functions.
 */
public object DeviceAppRules {
    public const val MAX_FILES: Int = 8
    public const val FILE_MAX_BYTES: Int = 12_288
    public const val MAX_APP_BYTES: Int = 24_576
    public const val MAX_CHUNK_BYTES: Int = 2_048
    public const val TRANSFER_CHUNK_BYTES: Int = 512
    public const val MIN_CHUNK_BYTES: Int = 128

    public val PERMISSIONS: Set<String> = setOf("audio", "mic", "battery")

    /** `^[a-z][a-z0-9_]{0,23}$`, strict (no trailing newline). */
    public fun isValidName(value: String): Boolean {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..24) return false
        val first = bytes[0].toInt() and 0xFF
        if (first !in 0x61..0x7A) return false
        for (i in 1 until bytes.size) {
            val b = bytes[i].toInt() and 0xFF
            if (b !in 0x61..0x7A && b !in 0x30..0x39 && b != 0x5F) return false
        }
        return true
    }

    /**
     * 1-3 segments of `[A-Za-z0-9_-]`, directories without extension, last segment
     * `stem.py` or `stem.json`, at most 64 UTF-8 bytes, no leading `.`.
     */
    public fun isValidPath(value: String): Boolean {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..64) return false
        val segments = value.split('/')
        if (segments.size !in 1..3) return false
        fun isSegmentByte(b: Int): Boolean =
            b in 0x41..0x5A || b in 0x61..0x7A || b in 0x30..0x39 || b == 0x5F || b == 0x2D
        fun isSegmentWord(s: String): Boolean {
            val sb = s.toByteArray(Charsets.UTF_8)
            return sb.isNotEmpty() && sb.all { isSegmentByte(it.toInt() and 0xFF) }
        }
        for (i in 0 until segments.size - 1) {
            if (!isSegmentWord(segments[i])) return false
        }
        val file = segments.last()
        val dot = file.lastIndexOf('.')
        if (dot <= 0) return false
        val stem = file.substring(0, dot)
        val ext = file.substring(dot + 1)
        return isSegmentWord(stem) && (ext == "py" || ext == "json")
    }

    /** 1-20 Unicode code points, none of general category Cc or Cf. */
    public fun isValidTitle(value: String): Boolean {
        var count = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            i += Character.charCount(cp)
            val cat = Character.getType(cp).toByte()
            if (cat == Character.CONTROL || cat == Character.FORMAT) return false
            count++
            if (count > 20) return false
        }
        return count in 1..20
    }

    /**
     * §3: closed 4-member object `name`, `title`, `version` (integer >= 1), `perms`.
     * Duplicate keys at any depth, any extra member, and `name != appName` are invalid.
     */
    public fun isValidManifest(appName: String, json: String): Boolean {
        val root = DeviceAppJson.parse(json) as? DeviceAppJson.Value.Obj ?: return false
        if (root.members.size != 4) return false
        fun member(name: String): DeviceAppJson.Value? {
            val key = DeviceAppJson.ByteArrayKey(name.toByteArray(Charsets.UTF_8))
            return root.members.firstOrNull { it.first == key }?.second
        }
        val name = (member("name") as? DeviceAppJson.Value.Str)?.value ?: return false
        if (name != appName || !isValidName(name)) return false
        val title = (member("title") as? DeviceAppJson.Value.Str)?.value ?: return false
        if (!isValidTitle(title)) return false
        val version = (member("version") as? DeviceAppJson.Value.Integer)?.raw ?: return false
        if (version.startsWith("-") || version == "0") return false
        val perms = (member("perms") as? DeviceAppJson.Value.Arr)?.items ?: return false
        val seen = HashSet<String>()
        for (item in perms) {
            val perm = (item as? DeviceAppJson.Value.Str)?.value ?: return false
            if (perm !in PERMISSIONS || !seen.add(perm)) return false
        }
        return true
    }

    public fun sha256Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val out = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            out.append(HEX[v ushr 4])
            out.append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    /** Path, UTF-8 byte size, and sha256 of each file's text in UTF-8 unsigned byte order. */
    public fun fileEntries(files: Map<String, String>): List<DeviceAppFileEntry> =
        files.keys.sortedWith(::compareUtf8Bytes).map { path ->
            val data = files.getValue(path).toByteArray(Charsets.UTF_8)
            DeviceAppFileEntry(path = path, size = data.size, sha256 = sha256Hex(data))
        }

    /** §4: sha256 of `<path>\t<size>\t<sha256>\n` lines sorted by path UTF-8 unsigned byte order. */
    public fun manifestDigest(entries: List<DeviceAppFileEntry>): String {
        val sorted = entries.sortedWith { a, b -> compareUtf8Bytes(a.path, b.path) }
        val text = buildString {
            for (e in sorted) {
                append(e.path).append('\t').append(e.size).append('\t').append(e.sha256).append('\n')
            }
        }
        return sha256Hex(text.toByteArray(Charsets.UTF_8))
    }

    internal fun compareUtf8Bytes(lhs: String, rhs: String): Int {
        val a = lhs.toByteArray(Charsets.UTF_8)
        val b = rhs.toByteArray(Charsets.UTF_8)
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            val diff = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private val HEX: CharArray = "0123456789abcdef".toCharArray()
}
