package com.manticlaw.app.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionLineParserTest {

    private val json = Json

    private fun argsOf(call: com.manticlaw.app.data.model.LlmToolCall) =
        json.parseToJsonElement(call.arguments).jsonObject

    private fun str(a: JsonObject, key: String): String =
        a[key]!!.jsonPrimitive.content

    private fun int(a: JsonObject, key: String): Int =
        a[key]!!.jsonPrimitive.content.toInt()

    @Test
    fun parsesTapCoordinates() {
        val calls = ActionLineParser.parse("ACTION: tap(540,1200)")
        assertEquals(1, calls.size)
        val a = argsOf(calls[0])
        assertEquals("device_action", calls[0].name)
        assertEquals("tap", str(a, "action"))
        assertEquals(540, int(a, "x"))
        assertEquals(1200, int(a, "y"))
    }

    @Test
    fun parsesTapElementByName() {
        val calls = ActionLineParser.parse("ACTION: tap_element(\"Search\", 2)")
        assertEquals(1, calls.size)
        assertEquals("tap_element", calls[0].name)
        val a = argsOf(calls[0])
        assertEquals("Search", str(a, "text"))
        assertEquals(2, int(a, "index"))
    }

    @Test
    fun parsesTypeWithEscaping() {
        val calls = ActionLineParser.parse("""ACTION: type("hello, \"world\"\nbye")""")
        assertEquals(1, calls.size)
        val a = argsOf(calls[0])
        assertEquals("type", str(a, "action"))
        assertEquals("hello, \"world\"\nbye", str(a, "text"))
    }

    @Test
    fun parsesLaunchByName() {
        val calls = ActionLineParser.parse("ACTION: launch(camera)")
        assertEquals(1, calls.size)
        val a = argsOf(calls[0])
        assertEquals("launch", str(a, "action"))
        assertEquals("camera", str(a, "package"))
    }

    @Test
    fun parsesOpenUrl() {
        val calls = ActionLineParser.parse("""ACTION: open_url("https://example.com")""")
        assertEquals(1, calls.size)
        assertEquals("open_url", calls[0].name)
        val a = argsOf(calls[0])
        assertEquals("https://example.com", str(a, "url"))
    }

    @Test
    fun rejectsNonHttpUrl() {
        val calls = ActionLineParser.parse("""ACTION: open_url("example.com")""")
        assertTrue(calls.isEmpty())
    }

    @Test
    fun parsesSwipeAndScroll() {
        val swipe = ActionLineParser.parse("ACTION: swipe(500,1200,500,300)").single()
        val a = argsOf(swipe)
        assertEquals("swipe", str(a, "action"))

        val scroll = ActionLineParser.parse("ACTION: scroll(down,0.3)").single()
        val s = argsOf(scroll)
        assertEquals("scroll", str(s, "action"))
        assertEquals("down", str(s, "direction"))
    }

    @Test
    fun parsesDoneAndNavigation() {
        assertEquals("done", str(argsOf(ActionLineParser.parse("ACTION: done").single()), "action"))
        assertEquals("back", str(argsOf(ActionLineParser.parse("ACTION: back").single()), "action"))
        assertEquals("home", str(argsOf(ActionLineParser.parse("ACTION: home").single()), "action"))
        assertEquals("enter", str(argsOf(ActionLineParser.parse("ACTION: enter").single()), "action"))
    }

    @Test
    fun skipsMalformedLines() {
        val calls = ActionLineParser.parse(
            """
            THOUGHT: I should open chrome.
            ACTION: tap(not_a_number, 5)
            ACTION: fake_action(1)
            ACTION: tap(10,20)
            RESPONSE: Done.
            """.trimIndent()
        )
        assertEquals(1, calls.size)
        val a = argsOf(calls[0])
        assertEquals(10, int(a, "x"))
    }

    @Test
    fun parsesMultipleActionsInOrder() {
        val calls = ActionLineParser.parse(
            """
            ACTION: launch(chrome)
            ACTION: wait(1500)
            ACTION: type("example.com")
            ACTION: enter
            ACTION: done
            """.trimIndent()
        )
        assertEquals(5, calls.size)
        assertEquals("device_action", calls[0].name)
        assertTrue(argsOf(calls[1]).containsKey("ms"))
    }

    @Test
    fun parsesPlainScrollDownWithoutParens() {
        val calls = ActionLineParser.parse("ACTION: scroll down")
        assertEquals(1, calls.size)
        assertEquals("down", str(argsOf(calls[0]), "direction"))
    }

    @Test
    fun emptyOrNullInput() {
        assertTrue(ActionLineParser.parse("").isEmpty())
        assertTrue(ActionLineParser.parse("Just a normal reply, no actions.").isEmpty())
        assertNull(ActionLineParser.parseLine("garbage line"))
    }

    @Test
    fun detectsXmlFunctionCallMarkupAsMalformed() {
        val result = ActionLineParser.parseDetailed(
            "<function_calls><invoke name=\"device_action\"><parameter name=\"action\">tap</parameter></invoke></function_calls>"
        )
        assertTrue(result is ActionLineParser.ParseResult.Malformed)
    }

    @Test
    fun parsesJsonToolBlockSuccessfully() {
        val raw = """{"tool": "web_search_duckduckgo", "params": {"query": "weather in tokyo"}}"""
        val result = ActionLineParser.parseDetailed(raw)
        assertTrue(result is ActionLineParser.ParseResult.Success)
        val calls = (result as ActionLineParser.ParseResult.Success).calls
        assertEquals(1, calls.size)
        assertEquals("web_search_duckduckgo", calls[0].name)
    }

    @Test
    fun parsesCodeBlockJsonDeviceActionSuccessfully() {
        val raw = """
            Here is the action:
            ```json
            {"action": "tap", "x": 500, "y": 800}
            ```
        """.trimIndent()
        val result = ActionLineParser.parseDetailed(raw)
        assertTrue(result is ActionLineParser.ParseResult.Success)
        val calls = (result as ActionLineParser.ParseResult.Success).calls
        assertEquals(1, calls.size)
        assertEquals("device_action", calls[0].name)
    }
}
