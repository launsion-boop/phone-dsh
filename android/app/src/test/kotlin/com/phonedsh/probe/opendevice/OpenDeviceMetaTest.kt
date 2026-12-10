// SPDX-License-Identifier: MIT
package com.phonedsh.probe.opendevice

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenDeviceMetaTest {
    private val validUuid = "ce6ec956-1111-4222-8333-123456789abc"
    private val validPin1 = "sha256/47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU="
    private val validPin2 = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
    private val validToken = "pdsh-open-device-secret-token-0123456789abcdef"

    private fun validMetaJson(logo: Any? = null): JSONObject = JSONObject().apply {
        put("v", 1)
        put("device_id", validUuid)
        put("title", "桌面机械臂 S3")
        put("chip", "esp32s3")
        put("fw_version", "1.2.0-rc.1+build42")
        put("caps", JSONArray().put("mcp").put("ota"))
        if (logo != null) put("logo", logo)
    }

    @Test
    fun parsesValidMetaWithoutLogoAndWithAllAllowedChipsAndCaps() {
        for (chip in OpenDeviceMeta.ALLOWED_CHIPS) {
            val obj = validMetaJson().put("chip", chip)
            val meta = OpenDeviceMeta.parse(obj)
            assertNotNull("Expected chip $chip to be accepted", meta)
            assertEquals(chip, meta!!.chip)
            assertEquals(validUuid, meta.deviceId)
            assertEquals("桌面机械臂 S3", meta.title)
            assertEquals("1.2.0-rc.1+build42", meta.fwVersion)
            assertNull(meta.logo)
        }

        val allCapsObj = validMetaJson().put(
            "caps",
            JSONArray(OpenDeviceMeta.ALLOWED_CAPS.toList()),
        )
        val allCapsMeta = OpenDeviceMeta.parse(allCapsObj)
        assertNotNull(allCapsMeta)
        assertEquals(OpenDeviceMeta.ALLOWED_CAPS, allCapsMeta!!.caps.toSet())
    }

    @Test
    fun parsesValidVectorAndPresetLogos() {
        val vectorLogo = JSONObject()
            .put("type", "vector")
            .put("viewbox", 24)
            .put("bg", "#111827")
            .put(
                "paths",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("d", "M12 2L4 7v10l8 5 8-5V7z")
                            .put("fill", "#22D3EE"),
                    )
                    .put(
                        JSONObject()
                            .put("d", "M12 7v10m-1.5-2.5c0 1e1 .5.5 2 2Z")
                            .put("stroke", "#FFFFFFCC")
                            .put("stroke_width", 2),
                    )
                    .put(
                        JSONObject()
                            .put("d", "M2 2L22 22")
                            .put("stroke", "#00FFAA"),
                    ),
            )

        val metaWithVector = OpenDeviceMeta.parse(validMetaJson(vectorLogo))
        assertNotNull(metaWithVector)
        val parsedVector = metaWithVector!!.logo as? OpenDeviceLogo.Vector
        assertNotNull(parsedVector)
        assertEquals(24, parsedVector!!.viewbox)
        assertEquals("#111827", parsedVector.bg)
        assertEquals(3, parsedVector.paths.size)
        assertEquals("#22D3EE", parsedVector.paths[0].fill)
        assertNull(parsedVector.paths[0].strokeWidth)
        assertEquals(2.0, parsedVector.paths[1].strokeWidth!!, 0.0001)
        // Default stroke_width = 1.0 when stroke is present and stroke_width omitted.
        assertEquals(1.0, parsedVector.paths[2].strokeWidth!!, 0.0001)

        for (preset in OpenDeviceMeta.ALLOWED_PRESET_LOGOS) {
            val presetObj = JSONObject().put("type", "preset").put("name", preset)
            val meta = OpenDeviceMeta.parse(validMetaJson(presetObj))
            assertNotNull(meta)
            assertEquals(OpenDeviceLogo.Preset(preset), meta!!.logo)
        }
    }

    @Test
    fun rejectsInvalidMetaFieldsStrictly() {
        // Wrong or non-integer version
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("v", 2)))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("v", "1")))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("v", 1.5)))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("v", true)))

        // Closed object rejects unknown root key
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("extra", "nope")))

        // Invalid device_id (uppercase or malformed UUID)
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("device_id", validUuid.uppercase())))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("device_id", "not-a-uuid")))

        // Invalid title (empty, blank, >40 chars, control chars)
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("title", "")))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("title", "   ")))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("title", "a".repeat(41))))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("title", "Arm\nS3")))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("title", "Arm\u0000S3")))

        // Unknown chip
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("chip", "esp8266")))

        // Invalid fw_version
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("fw_version", "")))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("fw_version", "1.0.0 beta")))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("fw_version", "1".repeat(33))))

        // Invalid caps: unknown, duplicate, non-string, missing
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("caps", JSONArray().put("unknown_cap"))))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("caps", JSONArray().put("mcp").put("mcp"))))
        assertNull(OpenDeviceMeta.parse(validMetaJson().put("caps", JSONArray().put(123))))
        val missingCaps = validMetaJson().apply { remove("caps") }
        assertNull(OpenDeviceMeta.parse(missingCaps))

        // Oversized payload > maxBytes
        assertNull(OpenDeviceMeta.parseJson(validMetaJson().toString(), maxBytes = 64))
    }

    @Test
    fun invalidLogosFailParseLogoAndDegradeGracefullyInsideDeviceMeta() {
        val invalidLogos = listOf(
            // Unknown type
            JSONObject().put("type", "raster").put("url", "https://example.com/a.png"),
            // Vector with forbidden arc command A/a
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0A5 5 0 0 1 10 10").put("fill", "#FFFFFF"))),
            // Coordinate exceeds viewbox * 4 (24 * 4 = 96)
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0L97 0").put("fill", "#FFFFFF"))),
            // Missing both fill and stroke
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0L10 10"))),
            // Viewbox out of bounds
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 15)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0L10 10").put("fill", "#FFFFFF"))),
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 1025)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0L10 10").put("fill", "#FFFFFF"))),
            // Invalid bg hex (alpha not allowed on bg per spec §4.3)
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("bg", "#11223344")
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0L10 10").put("fill", "#FFFFFF"))),
            // stroke_width out of (0, viewbox/2]
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0L10 10").put("stroke", "#FFFFFF").put("stroke_width", 13))),
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0L10 10").put("stroke", "#FFFFFF").put("stroke_width", 0))),
            // >128 path commands
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("paths", JSONArray().put(JSONObject().put("d", "M0 0" + "L1 1".repeat(128)).put("stroke", "#FFFFFF"))),
            // >16 paths
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 24)
                .put("paths", JSONArray().apply {
                    repeat(17) { put(JSONObject().put("d", "M0 0L1 1").put("fill", "#FFFFFF")) }
                }),
            // >2048 bytes vector logo
            JSONObject()
                .put("type", "vector")
                .put("viewbox", 1024)
                .put("paths", JSONArray().apply {
                    repeat(16) {
                        put(JSONObject().put("d", "M0 0" + "L100 100 ".repeat(18)).put("fill", "#112233"))
                    }
                }),
            // Unknown preset name
            JSONObject().put("type", "preset").put("name", "unicorn"),
            // Extra key in preset
            JSONObject().put("type", "preset").put("name", "robot").put("extra", 1),
        )

        for (badLogo in invalidLogos) {
            assertNull("Expected invalid logo to be rejected: $badLogo", OpenDeviceMeta.parseLogo(badLogo))
            // Per spec §4.2–§4.3, invalid logo degrades to null without breaking device.meta parsing.
            val meta = OpenDeviceMeta.parse(validMetaJson(badLogo))
            assertNotNull("Expected device.meta to degrade cleanly on invalid logo: $badLogo", meta)
            assertNull(meta!!.logo)
        }
    }

    @Test
    fun parsesAndValidatesPdshEnrollV1BundlesAndRedactsToString() {
        val rawDefaultPort = """{"v":1,"url":"https://pdsh-a1b2c3.local/mcp","pins":["$validPin1"],"token":"$validToken"}"""
        val parsed1 = OpenDeviceEnrollment.parse(rawDefaultPort)
        assertNotNull(parsed1)
        assertEquals("pdsh-a1b2c3.local", parsed1!!.host)
        assertEquals(443, parsed1.port)
        assertEquals("https://pdsh-a1b2c3.local", parsed1.baseOrigin)
        assertFalse("toString() must redact token", parsed1.toString().contains(validToken))
        assertTrue(parsed1.toString().contains("<redacted>"))

        val rawCustomPort = """{"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["$validPin1","$validPin2"],"token":"$validToken"}"""
        val parsed2 = OpenDeviceEnrollment.parse(rawCustomPort)
        assertNotNull(parsed2)
        assertEquals(8443, parsed2!!.port)
        assertEquals(2, parsed2.pins.size)

        // Reject explicit :443, leading zero port, IPv4 literal, xn-- A-label, duplicate pins, >512 bytes, short token, extra key
        val invalidBundles = listOf(
            """{"v":1,"url":"https://pdsh-a1b2c3.local:443/mcp","pins":["$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"https://pdsh-a1b2c3.local:08443/mcp","pins":["$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"https://192.168.1.50:8443/mcp","pins":["$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"https://xn--bcher-kva.local:8443/mcp","pins":["$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"https://PDSH-A1B2C3.local:8443/mcp","pins":["$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"https://pdsh-a1b2c3.local:8443/other","pins":["$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"http://pdsh-a1b2c3.local:8443/mcp","pins":["$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["$validPin1","$validPin1"],"token":"$validToken"}""",
            """{"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":[],"token":"$validToken"}""",
            """{"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["$validPin1"],"token":"too-short"}""",
            """{"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["$validPin1"],"token":"has space 01234567890123456789012345"}""",
            """{"v":1,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["$validPin1"],"token":"$validToken","extra":true}""",
            """{"v":2,"url":"https://pdsh-a1b2c3.local:8443/mcp","pins":["$validPin1"],"token":"$validToken"}""",
            rawDefaultPort + " ".repeat(512),
        )
        for (bad in invalidBundles) {
            assertNull("Expected invalid bundle to be rejected: $bad", OpenDeviceEnrollment.parse(bad))
        }
    }
}
