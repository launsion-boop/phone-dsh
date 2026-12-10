// phone-dsh — :net / com.phonedsh.adb: remembered Android TV directory (serial-keyed LRU).
// SPDX-License-Identifier: MIT
//
// Kotlin end of `Sources/PhoneDSHADB/TVDeviceDirectory.swift`. Records are keyed
// by `serial` so a TV that gets a new DHCP address updates its endpoint instead
// of creating duplicates, capped at 8 entries ordered newest-first.

package com.phonedsh.adb

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString

/**
 * One Android TV / ADB endpoint remembered across launches.
 *
 * `serial` is the stable identity: it survives DHCP changes so discovery can
 * match a new address to a previously connected TV.
 */
public data class TvDeviceRecord(
    public val serial: String,
    public val model: String,
    public val host: String,
    public val port: Int,
    public val mac: String? = null,
    public val lastSeenEpochSeconds: Long,
)

/**
 * Persists recently connected TVs and the last successful ADB endpoint.
 *
 * Uses [AdbSettingsStorage] with the same key names and JSON shape as iOS
 * `TVDeviceDirectory.swift`, serialized under an internal lock.
 */
public class TvDeviceDirectory(
    private val storage: AdbSettingsStorage = InMemoryAdbSettingsStorage(),
) {
    private val lock = Any()

    /** The most recent records, at most [CAPACITY], ordered by [TvDeviceRecord.lastSeenEpochSeconds] descending. */
    public fun records(): List<TvDeviceRecord> = synchronized(lock) {
        newestFirst(loadLocked()).take(CAPACITY)
    }

    /** Looks up a remembered TV by its stable device [serial]. */
    public fun findBySerial(serial: String): TvDeviceRecord? {
        val trimmed = serial.trim()
        if (trimmed.isEmpty()) return null
        return records().firstOrNull { it.serial == trimmed }
    }

    /** Looks up a remembered TV currently associated with [host]. */
    public fun findByHost(host: String): TvDeviceRecord? {
        val trimmed = host.trim()
        if (trimmed.isEmpty()) return null
        return records().firstOrNull { it.host == trimmed }
    }

    /**
     * Inserts or replaces [record] by `serial` (updating DHCP IP if changed),
     * evicts oldest entries beyond [CAPACITY], and updates [lastEndpoint].
     */
    public fun remember(record: TvDeviceRecord) {
        val normalized = validate(record)
        synchronized(lock) {
            val updated = loadLocked()
                .filterNot { it.serial == normalized.serial }
                .toMutableList()
            updated.add(normalized)
            val trimmed = newestFirst(updated).take(CAPACITY)
            storage.write(DEVICES_KEY, encodeRecords(trimmed))
            storage.write(LAST_ENDPOINT_KEY, encodeEndpoint(normalized.host, normalized.port))
        }
    }

    /** The endpoint of the last successful connection, or `null` before one exists. */
    public fun lastEndpoint(): AdbEndpoint? = synchronized(lock) { lastEndpointLocked() }

    /**
     * Removes a record by [serial]. If [lastEndpoint] points at the forgotten
     * device, it is cleared as well so the directory never auto-reconnects to a
     * removed TV.
     */
    public fun forget(serial: String): Boolean {
        val trimmed = serial.trim()
        if (trimmed.isEmpty()) return false
        return synchronized(lock) {
            val current = loadLocked()
            val removed = current.filter { it.serial == trimmed }
            if (removed.isEmpty()) return@synchronized false
            val remaining = current.filterNot { it.serial == trimmed }
            storage.write(DEVICES_KEY, encodeRecords(remaining))
            val last = lastEndpointLocked()
            if (last != null && removed.any { it.host == last.host && it.port == last.port }) {
                storage.write(LAST_ENDPOINT_KEY, "")
            }
            true
        }
    }

    private fun validate(record: TvDeviceRecord): TvDeviceRecord {
        val serial = record.serial.trim()
        require(serial.isNotEmpty() && !serial.contains('\u0000')) { "TV device serial must not be blank" }
        val endpoint = try {
            AdbEndpoint.of(record.host, record.port)
        } catch (failure: AdbFailure) {
            throw IllegalArgumentException(failure.message, failure)
        }
        val mac = record.mac?.trim()?.takeIf { it.isNotEmpty() }
        return TvDeviceRecord(
            serial = serial,
            model = record.model.trim(),
            host = endpoint.host,
            port = endpoint.port,
            mac = mac,
            lastSeenEpochSeconds = record.lastSeenEpochSeconds,
        )
    }

    private fun loadLocked(): List<TvDeviceRecord> {
        val raw = storage.read(DEVICES_KEY)
        if (raw.isNullOrBlank()) return emptyList()
        return try {
            val array = JsonValue.parse(raw) as? JsonArray ?: return emptyList()
            val parsed = ArrayList<TvDeviceRecord>(array.values.size)
            for (element in array.values) {
                val obj = element as? JsonObject ?: continue
                val serial = (obj["serial"] as? JsonString)?.value?.trim().orEmpty()
                val model = (obj["model"] as? JsonString)?.value?.trim().orEmpty()
                val host = (obj["host"] as? JsonString)?.value?.trim().orEmpty()
                val port = (obj["port"] as? JsonNumber)?.asLongOrNull()?.toInt() ?: continue
                val lastSeen = (obj["lastSeen"] as? JsonNumber)?.asLongOrNull() ?: continue
                val mac = (obj["mac"] as? JsonString)?.value?.trim()?.takeIf { it.isNotEmpty() }
                if (serial.isEmpty() || serial.contains('\u0000')) continue
                val endpoint = try {
                    AdbEndpoint.of(host, port)
                } catch (_: AdbFailure) {
                    continue
                }
                parsed.add(
                    TvDeviceRecord(
                        serial = serial,
                        model = model,
                        host = endpoint.host,
                        port = endpoint.port,
                        mac = mac,
                        lastSeenEpochSeconds = lastSeen,
                    ),
                )
            }
            parsed
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun lastEndpointLocked(): AdbEndpoint? {
        val raw = storage.read(LAST_ENDPOINT_KEY)
        if (raw.isNullOrBlank()) return null
        return try {
            val obj = JsonValue.parse(raw) as? JsonObject ?: return null
            val host = (obj["host"] as? JsonString)?.value?.trim().orEmpty()
            val port = (obj["port"] as? JsonNumber)?.asLongOrNull()?.toInt() ?: return null
            if (host.isEmpty() || port !in 1..65535) return null
            AdbEndpoint.of(host, port)
        } catch (_: Exception) {
            null
        }
    }

    private fun newestFirst(records: List<TvDeviceRecord>): List<TvDeviceRecord> =
        records.withIndex()
            .sortedWith(
                compareByDescending<IndexedValue<TvDeviceRecord>> { it.value.lastSeenEpochSeconds }
                    .thenBy { it.index },
            )
            .map { it.value }

    private fun encodeRecords(records: List<TvDeviceRecord>): String = JsonArray(
        records.map { rec ->
            val fields = linkedMapOf<String, JsonValue>(
                "serial" to JsonString(rec.serial),
                "model" to JsonString(rec.model),
                "host" to JsonString(rec.host),
                "port" to JsonNumber(rec.port.toString()),
                "lastSeen" to JsonNumber(rec.lastSeenEpochSeconds.toString()),
            )
            if (rec.mac != null) {
                fields["mac"] = JsonString(rec.mac)
            }
            JsonObject(fields)
        },
    ).toJsonString()

    private fun encodeEndpoint(host: String, port: Int): String = JsonObject(
        linkedMapOf(
            "host" to JsonString(host),
            "port" to JsonNumber(port.toString()),
        ),
    ).toJsonString()

    public companion object {
        public const val DEVICES_KEY: String = "phone-dsh.tv-discovery.devices.v1"
        public const val LAST_ENDPOINT_KEY: String = "phone-dsh.tv-discovery.last-endpoint.v1"
        public const val CAPACITY: Int = 8
    }
}
