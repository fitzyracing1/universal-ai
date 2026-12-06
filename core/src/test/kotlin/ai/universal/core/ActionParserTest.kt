// Copyright (c) 2026 Joshua Almeida
package ai.universal.core

import ai.universal.core.exec.ActionParseException
import ai.universal.core.exec.ActionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionParserTest {
    @Test fun parsesScriptForms() {
        assertEquals(2, ActionParser.parseScript("""{"actions":[{"type":"log","message":"a"},{"type":"http","url":"u"}]}""").size)
        assertEquals("http", ActionParser.parseScript("""[{"type":"http","url":"u"}]""")[0].type)
        assertEquals("u", ActionParser.parseScript("""{"type":"http","url":"u"}""")[0].str("url"))
    }

    @Test fun rejectsBadActions() {
        assertThrows(ActionParseException::class.java) { ActionParser.parseScript("""{"actions":[{"type":"rm_rf"}]}""") }
        assertThrows(ActionParseException::class.java) { ActionParser.parseScript("""[{"url":"x"}]""") }
        assertThrows(ActionParseException::class.java) { ActionParser.parseScript("not json") }
    }

    @Test fun extractsFencedBlocksFromModelText() {
        val text = "Sure, doing it now.\n```actions\n{\"actions\":[{\"type\":\"write_file\",\"path\":\"a.txt\",\"content\":\"hi\"}]}\n```\nDone."
        val a = ActionParser.extractFromModelText(text)
        assertEquals(1, a.size)
        assertEquals("write_file", a[0].type)
        assertTrue(ActionParser.extractFromModelText("no actions here").isEmpty())
    }

    @Test fun mapsToolCalls() {
        assertEquals("http", ActionParser.fromToolCall("http_request", """{"url":"https://x"}""")[0].type)
        val ip = ActionParser.fromToolCall("nexus_ip_recover", """{"mode":"radio","symbols":[1,2]}""")[0]
        assertEquals("nexus", ip.type)
        assertEquals("ip_radio", ip.str("tool"))
        assertEquals(2, ActionParser.fromToolCall("run_actions", """{"actions":[{"type":"log"},{"type":"log"}]}""").size)
        assertThrows(ActionParseException::class.java) { ActionParser.fromToolCall("format_disk", "{}") }
        assertEquals(18, ActionParser.openAiTools().size)
    }
}
