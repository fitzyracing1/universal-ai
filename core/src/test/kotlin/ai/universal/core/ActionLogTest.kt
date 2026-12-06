// Copyright (c) 2026 Joshua Almeida
package ai.universal.core

import ai.universal.core.log.ActionLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class ActionLogTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writesOneJsonObjectPerLineWithAllFields() {
        val f = tmp.newFile("actions.jsonl")
        val log = ActionLog(f, clock = { 1_796_000_000_000L })
        log.append("seed:demo", "http", buildJsonObject { put("url", "https://example.com") }, "ok",
            JsonPrimitive("hello"), null, 42)
        val lines = f.readLines()
        assertEquals(1, lines.size)
        val o = Json.parseToJsonElement(lines[0]).jsonObject
        assertEquals(setOf("seq", "time", "epoch_ms", "source", "action", "inputs", "status", "result", "error", "duration_ms"), o.keys)
        assertEquals("2026-11-30T00:53:20Z", o["time"]!!.toString().trim('"'))
        assertEquals("seed:demo", o["source"]!!.toString().trim('"'))
        assertEquals("42", o["duration_ms"].toString())
    }

    @Test fun isAppendOnlyAcrossInstancesAndSequenceContinues() {
        val f = tmp.newFile("actions.jsonl")
        ActionLog(f).append("app", "a", JsonPrimitive(1), "ok")
        ActionLog(f).append("app", "b", JsonPrimitive(2), "error", error = "boom")
        val entries = ActionLog(f).readAll()
        assertEquals(listOf(1L, 2L), entries.map { it.seq })
        assertEquals(listOf("a", "b"), entries.map { it.action })
        assertEquals("boom", entries[1].error)
        assertNull(entries[0].error)
    }

    @Test fun recordLogsErrorsAndRethrows() {
        val log = ActionLog(tmp.newFile("x.jsonl"))
        val r = runCatching { log.record<Unit>("app", "fail", JsonPrimitive("in"), { JsonPrimitive("never") }) { error("nope") } }
        assertTrue(r.isFailure)
        val e = log.readAll().single()
        assertEquals("error", e.status)
        assertTrue(e.error!!.contains("nope"))
    }

    @Test fun clipsHugeFieldsAndExports() {
        val log = ActionLog(tmp.newFile("y.jsonl"), maxFieldChars = 100)
        log.append("app", "big", JsonPrimitive("x".repeat(1000)), "ok")
        val e = log.readAll().single()
        assertTrue(e.inputs.toString().contains("truncated"))
        val out = ByteArrayOutputStream()
        log.exportTo(out)
        assertEquals(log.file.readText(), out.toString())
    }
}
