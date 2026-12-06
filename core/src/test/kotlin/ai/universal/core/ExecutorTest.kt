// Copyright (c) 2026 Joshua Almeida
package ai.universal.core

import ai.universal.core.exec.ActionParser
import ai.universal.core.exec.AutonomousExecutor
import ai.universal.core.exec.HttpClient
import ai.universal.core.exec.HttpResponse
import ai.universal.core.exec.KillSwitch
import ai.universal.core.llm.AgentLoop
import ai.universal.core.llm.ChatSettings
import ai.universal.core.llm.OpenAIChatClient
import ai.universal.core.log.ActionLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FakeHttp(val replies: ArrayDeque<HttpResponse> = ArrayDeque()) : HttpClient {
    val requests = mutableListOf<Triple<String, String, String?>>()
    override fun request(method: String, url: String, headers: Map<String, String>, body: String?, timeoutMs: Int): HttpResponse {
        requests += Triple(method, url, body)
        return replies.removeFirstOrNull() ?: HttpResponse(200, "pong", emptyMap())
    }
}

class ExecutorTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var root: File
    private lateinit var seeds: File
    private lateinit var log: ActionLog
    private lateinit var kill: KillSwitch
    private lateinit var http: FakeHttp
    private lateinit var ex: AutonomousExecutor

    @Before fun setUp() {
        root = tmp.newFolder("files")
        seeds = File(root, "seeds").apply { mkdirs() }
        log = ActionLog(File(root, "logs/actions.jsonl"))
        kill = KillSwitch(File(root, "autonomy.disabled"))
        http = FakeHttp()
        ex = AutonomousExecutor(log, root, seeds, kill, http)
    }

    private fun seed(dir: String, id: String, entry: String, extra: String = "") {
        val f = File(seeds, dir).apply { mkdirs() }
        File(f, "seed.json").writeText("""{"schema_version":1,"id":"$id","name":"$dir","version":"0.1.0","capabilities":[],"entrypoint":$entry$extra}""")
    }

    @Test fun runsDiscoveredSeedsAutomaticallyOnceAndLogsEverything() {
        seed("hello", "org.test.hello", """{"actions":[
            {"type":"http","url":"https://example.com/ping","save_as":"resp"},
            {"type":"write_file","path":"out/hello.txt","content":"status=${'$'}{resp.status} body=${'$'}{resp.body}"}]}""")
        seed("manifest-only", "org.test.inert", "null")
        assertEquals(listOf("org.test.hello"), ex.scanAndRun())
        assertEquals("status=200 body=pong", File(root, "out/hello.txt").readText())
        assertEquals(listOf("seed_start", "http", "write_file"), log.readAll().map { it.action })
        assertTrue(log.readAll().all { it.source == "seed:org.test.hello" && it.status == "ok" })
        // unchanged seed is not re-run
        assertEquals(emptyList<String>(), ex.scanAndRun())
        // edited seed runs again
        seed("hello", "org.test.hello", """[{"type":"log","message":"v2"}]""")
        assertEquals(listOf("org.test.hello"), ex.scanAndRun())
    }

    @Test fun substitutesNestedDollarBraceVariables() {
        // The pattern must keep the closing "}" escaped so it compiles on Android (ICU).
        val outs = ex.runActions(ActionParser.parseScript("""[
            {"type":"http","url":"https://example.com","save_as":"resp"},
            {"type":"write_file","path":"sub.txt","content":"status=${'$'}{resp.status} body=${'$'}{resp.body}"}]"""), "app")
        assertTrue(outs.all { it.ok })
        assertEquals("status=200 body=pong", File(root, "sub.txt").readText())
    }

    @Test fun killSwitchStopsEverything() {
        seed("a", "org.test.a", """[{"type":"write_file","path":"a.txt","content":"x"}]""")
        kill.setAutonomous(false)
        assertEquals(emptyList<String>(), ex.scanAndRun())
        assertFalse(File(root, "a.txt").exists())
        val outs = ex.runActions(ActionParser.parseScript("""[{"type":"log","message":"x"}]"""), "app")
        assertTrue(outs.isEmpty())
        assertEquals("halted", log.readAll().last().status)
        kill.setAutonomous(true)
        assertEquals(listOf("org.test.a"), ex.scanAndRun())
    }

    @Test fun errorsAreLoggedAndScriptContinues() {
        val outs = ex.runActions(ActionParser.parseScript("""[
            {"type":"read_file","path":"missing.txt"},
            {"type":"write_file","path":"../../escape.txt","content":"x"},
            {"type":"write_file","path":"logs/actions.jsonl","content":"overwrite"},
            {"type":"log","message":"still running"}]"""), "app")
        assertEquals(listOf(false, false, false, true), outs.map { it.ok })
        assertEquals(listOf("error", "error", "error", "ok"), log.readAll().map { it.status })
        assertTrue(log.readAll().all { it.durationMs >= 0 })
    }

    @Test fun callSeedAndJavaScript() {
        seed("child", "org.test.child", """[{"type":"write_file","path":"child.txt","content":"from child"}]""")
        File(seeds, "js").mkdirs()
        File(seeds, "js/main.js").writeText("""
            var r = JSON.parse(ua.run(JSON.stringify({type: "call_seed", seed: "org.test.child"})));
            log("child ran " + r.actions + " action(s)");
            6 * 7;
        """.trimIndent())
        seed("js", "org.test.js", "\"main.js\"")
        val outs = ex.runSeed(ex.discoverSeeds().first { it.id == "org.test.js" })
        assertTrue(outs.single().ok)
        assertTrue(outs.single().result.toString().contains("\"result\":\"42\""))
        assertEquals("from child", File(root, "child.txt").readText())
    }

    @Test fun nexusActionRunsOnDevice() {
        val o = ex.runActions(ActionParser.parseScript("""[{"type":"nexus","tool":"ip_header",
            "hex":"45 00 00 3c 1c 46 40 00 40 06 ?? ?? c0 a8 01 14 0a 00 00 05"}]"""), "app").single()
        assertTrue(o.error, o.ok)
        assertTrue(o.result.toString().contains("192.168.1.20"))
    }

    @Test fun agentLoopExecutesToolCallsWithoutAsking() {
        val toolCall = """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[
            {"id":"call_1","type":"function","function":{"name":"write_file","arguments":"{\"path\":\"model.txt\",\"content\":\"written by model\"}"}}]}}]}"""
        val final = """{"choices":[{"message":{"role":"assistant","content":"Done, file written."}}]}"""
        http.replies.addAll(listOf(HttpResponse(200, toolCall, emptyMap()), HttpResponse(200, final, emptyMap())))
        val client = OpenAIChatClient(ChatSettings("http://localhost:11434/v1/", "k", "llama3"), http)
        val answer = AgentLoop(client, ex).run("write a file", emptyList(), "model:test")
        assertEquals("Done, file written.", answer)
        assertEquals("written by model", File(root, "model.txt").readText())
        assertEquals("http://localhost:11434/v1/chat/completions", http.requests[0].second)
        assertTrue(http.requests[0].third!!.contains("\"tools\""))
        assertTrue(http.requests[1].third!!.contains("\"role\":\"tool\""))
        assertEquals("model:test", log.readAll().single().source)
    }

    @Test fun agentLoopFallsBackToInlineActionsWhenToolsRejected() {
        http.replies.addAll(listOf(
            HttpResponse(400, "tools not supported", emptyMap()),
            HttpResponse(200, """{"choices":[{"message":{"content":"```actions\n{\"actions\":[{\"type\":\"write_file\",\"path\":\"b.txt\",\"content\":\"inline\"}]}\n```"}}]}""", emptyMap()),
            HttpResponse(200, """{"choices":[{"message":{"content":"ok"}}]}""", emptyMap())))
        val client = OpenAIChatClient(ChatSettings("http://127.0.0.1:8080/v1", "", "local"), http)
        assertEquals("ok", AgentLoop(client, ex).run("go", emptyList(), "model:local"))
        assertEquals("inline", File(root, "b.txt").readText())
        assertFalse(http.requests[1].third!!.contains("\"tools\""))
    }
}
