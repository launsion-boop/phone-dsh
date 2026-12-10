// SPDX-License-Identifier: MIT
package com.phonedsh.probe.blelink

import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString
import com.phonedsh.bot.deviceapp.DeviceAppRules
import com.phonedsh.bot.deviceapp.DeviceAppTools
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Durable idempotency journal for Link tool calls (`spec/device/v1/ble-link.md`).
 * An existing intent is query-only and never re-uploaded; staging intents
 * (`app.begin`/`app.put`/`app.abort`) may be pruned after an install finishes,
 * whereas `app.commit` or any other durable action is NEVER pruned.
 */
public class LinkToolJournal(
    public val directory: File,
) {
    public data class Intent(
        public val requestId: UUID,
        public val deviceId: String,
        public val name: String,
        public val argumentsJson: String,
        public val fingerprintHex: String,
    )

    public data class PreparedIntent(
        public val intent: Intent,
        public val fresh: Boolean,
    )

    @Synchronized
    public fun prepare(
        key: String,
        deviceId: String,
        name: String,
        arguments: JsonValue,
    ): PreparedIntent {
        val keyBytes = key.toByteArray(Charsets.UTF_8)
        if (keyBytes.isEmpty() || keyBytes.size > 256) {
            throw LinkFailure("Link calls require a journal idempotency key")
        }
        val canonicalArgs = arguments.toJsonString()
        val fpInput = JsonObject(
            linkedMapOf(
                "device" to JsonString(deviceId),
                "name" to JsonString(name),
                "args" to arguments,
            ),
        ).toJsonString().toByteArray(Charsets.UTF_8)
        val fingerprintHex = DeviceAppRules.sha256Hex(fpInput)
        val file = intentFile(key)
        if (file.isFile) {
            val old = decodeIntent(file.readText(Charsets.UTF_8))
            if (old.fingerprintHex != fingerprintHex) {
                throw LinkFailure("Idempotency key conflict")
            }
            return PreparedIntent(intent = old, fresh = false)
        }
        if (!directory.exists() && !directory.mkdirs()) {
            throw LinkFailure("Cannot create Link intent directory")
        }
        val existingCount = directory.listFiles()?.count { it.name.endsWith(".json") } ?: 0
        if (existingCount >= MAX_INTENTS) {
            throw LinkFailure("Link intent storage full")
        }
        val intent = Intent(
            requestId = UUID.randomUUID(),
            deviceId = deviceId,
            name = name,
            argumentsJson = canonicalArgs,
            fingerprintHex = fingerprintHex,
        )
        writeAtomically(file, encodeIntent(intent))
        return PreparedIntent(intent = intent, fresh = true)
    }

    /**
     * Drops only staging intents (`app.begin`/`app.put`/`app.abort`) matching [keys].
     * Never removes `app.commit` or any other durable intent.
     */
    @Synchronized
    public fun removeStagingIntents(keys: List<String>): Int {
        var removed = 0
        for (key in keys) {
            val file = intentFile(key)
            if (!file.isFile) continue
            val intent = runCatching { decodeIntent(file.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
            if (intent.name !in DeviceAppTools.staging) continue
            if (file.delete()) removed++
        }
        return removed
    }

    @Synchronized
    public fun find(deviceId: String, requestId: UUID): Intent {
        val files = directory.listFiles()?.filter { it.isFile && it.name.endsWith(".json") }.orEmpty()
        if (files.size > MAX_INTENTS) {
            throw LinkFailure("Link intent storage corrupt")
        }
        for (file in files) {
            val record = decodeIntent(file.readText(Charsets.UTF_8))
            if (record.requestId == requestId && record.deviceId == deviceId) return record
        }
        throw LinkFailure("Unknown local Link request; refusing to query another tool's result")
    }

    private fun intentFile(key: String): File {
        val name = DeviceAppRules.sha256Hex(key.toByteArray(Charsets.UTF_8)) + ".json"
        return File(directory, name)
    }

    private fun writeAtomically(target: File, content: String) {
        val tmp = File(directory, "${target.name}.tmp.${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw LinkFailure("Cannot persist Link intent: ${t.message}")
        }
    }

    private fun encodeIntent(intent: Intent): String = JsonObject(
        linkedMapOf(
            "requestID" to JsonString(intent.requestId.toString().lowercase()),
            "deviceID" to JsonString(intent.deviceId),
            "name" to JsonString(intent.name),
            "arguments" to JsonValue.parse(intent.argumentsJson),
            "fingerprint" to JsonString(intent.fingerprintHex),
        ),
    ).toJsonString()

    private fun decodeIntent(text: String): Intent {
        val obj = JsonValue.parse(text) as? JsonObject
            ?: throw LinkFailure("Corrupt Link intent record")
        val reqId = (obj["requestID"] as? JsonString)?.value?.let(UUID::fromString)
            ?: throw LinkFailure("Corrupt Link intent requestID")
        val deviceId = (obj["deviceID"] as? JsonString)?.value
            ?: throw LinkFailure("Corrupt Link intent deviceID")
        val name = (obj["name"] as? JsonString)?.value
            ?: throw LinkFailure("Corrupt Link intent name")
        val args = obj["arguments"] ?: throw LinkFailure("Corrupt Link intent arguments")
        val fp = (obj["fingerprint"] as? JsonString)?.value
            ?: throw LinkFailure("Corrupt Link intent fingerprint")
        return Intent(
            requestId = reqId,
            deviceId = deviceId,
            name = name,
            argumentsJson = args.toJsonString(),
            fingerprintHex = fp,
        )
    }

    public companion object {
        public const val MAX_INTENTS: Int = 4_096
    }
}
