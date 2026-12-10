// SPDX-License-Identifier: MIT
package com.phonedsh.probe.opendevice

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Drives the real `pdsh-enroll-v1` and `pdsh-lan-pair-v1` decoders/encoders with the shared
 * valid and invalid goldens (`spec/device/v1/golden/open-device-*.json`).
 */
class OpenDeviceGoldenTest {
    private fun repoRoot(): File {
        var directory: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (directory != null) {
            val current = directory ?: break
            if (File(current, "spec/device/v1/golden").isDirectory) return current
            directory = current.parentFile
        }
        error("repository root not found")
    }

    private fun golden(relative: String): JSONObject =
        JSONObject(File(repoRoot(), relative).readText(Charsets.UTF_8))

    private fun cases(array: JSONArray): List<JSONObject> =
        (0 until array.length()).map { array.getJSONObject(it) }

    private fun strings(array: JSONArray): List<String> =
        (0 until array.length()).map { array.getString(it) }

    @Test
    fun enrollmentGoldenVectors() {
        val document = golden("spec/device/v1/golden/open-device-enrollment.json")
        for (case in cases(document.getJSONArray("cases"))) {
            val name = case.getString("name")
            val payload = case.getString("payload")
            when (case.getString("expect")) {
                "valid" -> {
                    val bundle = OpenDeviceEnrollment.parse(payload) ?: error("$name must parse")
                    assertEquals(name, case.getString("host"), bundle.host)
                    assertEquals(name, case.getInt("port"), bundle.port)
                    assertEquals(
                        name,
                        strings(case.getJSONArray("pins")),
                        bundle.pins,
                    )
                    assertEquals(name, case.getString("token"), bundle.token)
                }
                "invalid" -> assertNull(name, OpenDeviceEnrollment.parse(payload))
                else -> error("unknown expect for $name")
            }
        }
    }

    @Test
    fun lanPairRequestGoldenVectors() {
        val document = golden("spec/device/v1/golden/open-device-lan-pair.json")
        for (case in cases(document.getJSONArray("request"))) {
            val name = case.getString("name")
            val payload = case.getString("payload")
            when (case.getString("expect")) {
                "valid" -> {
                    val request = OpenDeviceLanPair.parseRequest(payload)
                    assertEquals(name, case.getString("clientName"), request.clientName)
                    assertEquals(name, case.getString("pairSecret"), request.pairSecret)
                    assertEquals(
                        name,
                        payload,
                        OpenDeviceLanPair.encodeRequest(request.clientName, request.pairSecret)
                            .toString(Charsets.UTF_8),
                    )
                }
                "invalid" -> {
                    val rejected = runCatching { OpenDeviceLanPair.parseRequest(payload) }.isFailure
                    assertTrue(name, rejected)
                }
                else -> error("unknown expect for $name")
            }
        }
    }

    @Test
    fun lanPairPollGoldenVectors() {
        val document = golden("spec/device/v1/golden/open-device-lan-pair.json")
        for (case in cases(document.getJSONArray("poll"))) {
            val name = case.getString("name")
            val payload = case.getString("payload")
            when (case.getString("expect")) {
                "valid" -> {
                    val secret = OpenDeviceLanPair.parsePoll(payload)
                    assertEquals(name, case.getString("pairSecret"), secret)
                    assertEquals(
                        name,
                        payload,
                        OpenDeviceLanPair.encodePoll(secret).toString(Charsets.UTF_8),
                    )
                }
                "invalid" -> {
                    val rejected = runCatching { OpenDeviceLanPair.parsePoll(payload) }.isFailure
                    assertTrue(name, rejected)
                }
                else -> error("unknown expect for $name")
            }
        }
    }

    @Test
    fun lanPairResponseGoldenVectors() {
        val document = golden("spec/device/v1/golden/open-device-lan-pair.json")
        for (case in cases(document.getJSONArray("response"))) {
            val name = case.getString("name")
            val payload = case.getString("payload")
            when (case.getString("expect")) {
                "valid" -> {
                    val response = OpenDeviceLanPair.parseResponse(payload)
                    val expected = case.optString("status", "")
                    when (response) {
                        is OpenDeviceLanPair.Response.Pending -> assertEquals(name, "pending", expected)
                        OpenDeviceLanPair.Response.Denied -> assertEquals(name, "denied", expected)
                        OpenDeviceLanPair.Response.Expired -> assertEquals(name, "expired", expected)
                        is OpenDeviceLanPair.Response.Error -> assertEquals(name, "", expected)
                        is OpenDeviceLanPair.Response.Approved -> {
                            assertEquals(name, "approved", expected)
                            assertEquals(name, case.getString("host"), response.enrollment.host)
                            assertEquals(name, case.getInt("port"), response.enrollment.port)
                            assertEquals(
                                name,
                                strings(case.getJSONArray("pins")),
                                response.enrollment.pins,
                            )
                        }
                    }
                }
                "invalid" -> {
                    val rejected = runCatching { OpenDeviceLanPair.parseResponse(payload) }.isFailure
                    assertTrue(name, rejected)
                }
                else -> error("unknown expect for $name")
            }
        }
    }

    @Test
    fun generatedPairSecretIs128BitLowercaseHex() {
        val first = OpenDeviceLanPair.generatePairSecret()
        val second = OpenDeviceLanPair.generatePairSecret()
        assertTrue(OpenDeviceLanPair.isValidPairSecret(first))
        assertTrue(OpenDeviceLanPair.isValidPairSecret(second))
        assertTrue(first != second)
        assertNotNull(OpenDeviceLanPair.encodePoll(first))
    }
}
