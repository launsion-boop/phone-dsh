// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.venus: VenusAction parsing, normalization & strict literal tests.
package com.phonedsh.venus

import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VenusActionTest {

    @Test
    fun parseStandardTagsSwipeTypeLaunchAndScroll() {
        val click = VenusAction.parse("<think>open it</think>\n<action>Click(point=(120, 845))</action>")
        assertEquals("click", click.name)
        assertEquals(listOf(PhonePoint(120.0, 845.0)), click.points)
        assertEquals("Click(point=(120, 845))", click.raw)

        val swipe = VenusAction.parse("<action>Swipe(start=[500,800], end=(500,200))</action>")
        assertEquals("swipe", swipe.name)
        assertEquals(listOf(PhonePoint(500.0, 800.0), PhonePoint(500.0, 200.0)), swipe.points)

        val type = VenusAction.parse("<action>Type(content='电池')</action>")
        assertEquals("type", type.name)
        assertEquals("电池", type.text)

        val escaped = VenusAction.parse("<action>Type(content='a\\'b\\nline2')</action>")
        assertEquals("a'b\nline2", escaped.text)

        val launch = VenusAction.parse("<action>LaunchApp(app=\"Settings\")</action>")
        assertEquals("launchapp", launch.name)
        assertEquals("Settings", launch.text)

        val finished = VenusAction.parse("<action>Finished(content='电量 80%')</action>")
        assertEquals("finished", finished.name)
        assertEquals("电量 80%", finished.text)

        val scroll = VenusAction.parse("Scroll(point=(500,500), direction='down')")
        assertEquals("scroll", scroll.name)
        assertEquals("down", scroll.direction)
        assertEquals(listOf(PhonePoint(500.0, 500.0)), scroll.points)

        assertEquals("pressback", VenusAction.parse("<action>PressBack()</action>").name)
        assertEquals("presshome", VenusAction.parse("<action>PressHome()</action>").name)
        assertEquals("pressrecent", VenusAction.parse("<action>PressRecent()</action>").name)
        assertEquals("wait", VenusAction.parse("<action>Wait()</action>").name)
        assertEquals("calluser", VenusAction.parse("<action>CallUser(content='请扫码')</action>").name)
    }

    @Test
    fun parseLastActionWinsAndHandlesStopTruncatedClosingTag() {
        val multiple = VenusAction.parse(
            "<action>Click(point=(10,20))</action>\n<think>change mind</think>\n<action>PressBack()</action>",
        )
        assertEquals("pressback", multiple.name)
        assertTrue(multiple.points.isEmpty())

        // stop: ["</action>"] leaves the closing tag absent.
        val truncatedClick = VenusAction.parse("<think>open it</think>\n<action>Click(point=(120, 845))")
        assertEquals("click", truncatedClick.name)
        assertEquals(listOf(PhonePoint(120.0, 845.0)), truncatedClick.points)

        val truncatedLaunch = VenusAction.parse("<think>t</think><action>LaunchApp(app='小红书')")
        assertEquals("launchapp", truncatedLaunch.name)
        assertEquals("小红书", truncatedLaunch.text)
    }

    @Test
    fun parseMultilineThoughtAndActionLineFallbackAndPureThoughtUnknown() {
        val actionLine = VenusAction.parse("Thought: first line\nsecond line\nAction: Click(point=(1,2))")
        assertEquals("click", actionLine.name)
        assertEquals(listOf(PhonePoint(1.0, 2.0)), actionLine.points)

        val pureThought = VenusAction.parse(
            "Thought: The user wants to check battery.\nThe screen shows settings.\nHmm, wait",
        )
        assertEquals("thought", pureThought.name)
        assertTrue(pureThought.name !in PhoneAgent.KNOWN_ACTIONS)
    }

    @Test
    fun parseJsonFallbacksAlignWithSwiftIPhoneAction() {
        val scrollToSwipe = VenusAction.parse(
            "Thought: scroll a bit.\nAction: {\"action_type\": \"scroll\", \"start_coordinate\": [499, 874], \"end_coordinate\": [499, 500]}",
        )
        assertEquals("swipe", scrollToSwipe.name)
        assertEquals(listOf(PhonePoint(499.0, 874.0), PhonePoint(499.0, 500.0)), scrollToSwipe.points)

        val launchJson = VenusAction.parse(
            """The user wants to open the app. {"action_type": "LaunchApp", "app_name": "小红书"}""",
        )
        assertEquals("launchapp", launchJson.name)
        assertEquals("小红书", launchJson.text)

        val typeJson = VenusAction.parse("""{"action_type": "Type", "text": "电池 \"80%\""}""")
        assertEquals("type", typeJson.name)
        assertEquals("电池 \"80%\"", typeJson.text)

        val scrollDirJson = VenusAction.parse("""{"action_type": "scroll", "direction": "up"}""")
        assertEquals("scroll", scrollDirJson.name)
        assertEquals("up", scrollDirJson.direction)
    }

    @Test
    fun parseBoundsOversizedReplySafelyWithoutCrashing() {
        val huge = "A".repeat(VenusAction.MAX_REPLY_BYTES + 20_000)
        val parsed = VenusAction.parse(huge)
        assertTrue(parsed.raw.toByteArray(Charsets.UTF_8).size <= VenusAction.MAX_REPLY_BYTES)
    }

    @Test
    fun normalizedAndToPixelHandlePixelScalingClampingAndNonFiniteValues() {
        val pixel = VenusAction.normalized(PhonePoint(1170.0, 2532.0), width = 1170, height = 2532)
        assertEquals(1000.0, pixel.x, 0.01)
        assertEquals(1000.0, pixel.y, 0.01)

        val inRange = VenusAction.normalized(PhonePoint(400.0, 700.0), width = 600, height = 1300)
        assertEquals(PhonePoint(400.0, 700.0), inRange)

        val negative = VenusAction.normalized(PhonePoint(-50.0, -1.0), width = 1080, height = 2400)
        assertEquals(PhonePoint(0.0, 0.0), negative)

        val oversized = VenusAction.normalized(PhonePoint(5000.0, 9000.0), width = 1080, height = 2400)
        assertEquals(PhonePoint(1000.0, 1000.0), oversized)

        val nonFinite = VenusAction.normalized(
            PhonePoint(Double.NaN, Double.POSITIVE_INFINITY),
            width = 1080,
            height = 2400,
        )
        assertEquals(PhonePoint(0.0, 0.0), nonFinite)

        // Boundary 1000 maps strictly to width-1 / height-1 (never out of display bounds).
        assertEquals(1079 to 2399, VenusAction.toPixel(PhonePoint(1000.0, 1000.0), 1080, 2400))
        assertEquals(0 to 0, VenusAction.toPixel(PhonePoint(-10.0, -10.0), 1080, 2400))
        assertEquals(540 to 1200, VenusAction.toPixel(PhonePoint(500.0, 500.0), 1080, 2400))
        assertEquals(0 to 0, VenusAction.toPixel(PhonePoint(500.0, 500.0), 0, 2400))
    }

    @Test
    fun parseStrictMatchesSwiftVenusActionProposalsAndCoordinates() {
        val click = VenusAction.parseStrict(
            "<think>hidden</think><action>Click(point=(500,999))</action>",
            width = 1200,
            height = 2400,
        )
        assertEquals("android_tap", click.tool)
        assertEquals(mapOf("x" to JsonNumber("600"), "y" to JsonNumber("2397")), click.arguments)

        val swipe = VenusAction.parseStrict(
            "<action>Swipe(start=[0,500],end=(999,500))</action>",
            width = 1000,
            height = 2000,
        )
        assertEquals("android_swipe", swipe.tool)
        assertEquals(JsonNumber("999"), swipe.arguments["endX"])
        assertEquals(JsonNumber("1000"), swipe.arguments["y"])

        val type = VenusAction.parseStrict(
            "<action>Type(content='a\\'b; \$(test)')</action>",
            width = 1,
            height = 1,
        )
        assertEquals("android_input_text", type.tool)
        assertEquals(JsonString("a'b; \$(test)"), type.arguments["text"])

        val quotedUiTarsPoint = VenusAction.parseStrict(
            "<action>Click(point='(500,750)')</action>",
            width = 1200,
            height = 2400,
        )
        assertEquals(mapOf("x" to JsonNumber("600"), "y" to JsonNumber("1800")), quotedUiTarsPoint.arguments)

        for (name in listOf("Finished", "Answer", "CallUser")) {
            val done = VenusAction.parseStrict("<action>$name(content='done')</action>", width = 1, height = 1)
            assertNull(done.tool)
            assertEquals("done", done.message)
        }
        assertNull(VenusAction.parseStrict("<action>Wait()</action>", width = 1, height = 1).tool)
    }

    @Test
    fun parseStrictSupportsAutoGlmAndUiTarsModels() {
        val autoGlm = VenusAction.parseStrict(
            "I should tap the button.\ndo(action=\"Tap\", element=[499,753])",
            width = 1200,
            height = 2000,
            model = "autoglm-phone-9b",
        )
        assertEquals("android_tap", autoGlm.tool)
        assertEquals(JsonNumber("598"), autoGlm.arguments["x"])

        val finish = VenusAction.parseStrict(
            "finish(message=\"done\")",
            width = 1200,
            height = 2000,
            model = "autoglm-phone-9b",
        )
        assertNull(finish.tool)
        assertEquals("done", finish.message)

        val uiTars = VenusAction.parseStrict(
            "Action: click(start_box='(364,903)')",
            width = 1200,
            height = 2000,
            model = "ui-tars-1.5-7b",
            coordinateWidth = 728,
            coordinateHeight = 1204,
        )
        assertEquals(mapOf("x" to JsonNumber("600"), "y" to JsonNumber("1500")), uiTars.arguments)

        assertThrows(VenusFailure::class.java) {
            VenusAction.parseStrict(
                "Action: click(start_box='(500,1300)')",
                width = 1200,
                height = 2000,
                model = "ui-tars-1.5-7b",
                coordinateWidth = 728,
                coordinateHeight = 1204,
            )
        }
        assertThrows(VenusFailure::class.java) {
            VenusAction.parseStrict(
                "Action: click(start_box='(364,903)')",
                width = 1200,
                height = 2000,
                model = "ui-tars-1.5-7b",
            )
        }
    }

    @Test
    fun parseStrictRejectsCodeInjectionMalformedCoordinatesAndMultipleActions() {
        val invalidInputs = listOf(
            "Click(point=(500,500))",
            "<action>Click(point=(500,500)</action>",
            "<action>Click(point=(1000,500))</action>",
            "<action>Click(point=(-1,500))</action>",
            "<action>Click(point=(True,2))</action>",
            "<action>Click(point=__import__('os'))</action>",
            "<action>Click(point='(500,750); evil()')</action>",
            "<action>Click(point=(1,2)); PressHome()</action>",
            "<action>Click(point=(1,2),point=(3,4))</action>",
            "<action>PressHome()</action><action>PressBack()</action>",
            "<action>Type(content='中文')</action>",
            "<action>Type(content='hello%sworld')</action>",
        )
        for (input in invalidInputs) {
            assertThrows("Expected failure for: $input", VenusFailure::class.java) {
                VenusAction.parseStrict(input, width = 100, height = 200)
            }
        }
        val unsupported = assertThrows(VenusFailure::class.java) {
            VenusAction.parseStrict("<action>LaunchApp(app='Settings')</action>", width = 100, height = 200)
        }
        assertEquals("venus_action_unsupported", unsupported.code)
    }
}
