package ai.universal.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.universal.core.exec.ActionParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Runs on an emulator in CI: the executor, Rhino JS and the Nexus decoder on real ART. */
@RunWith(AndroidJUnit4::class)
class OnDeviceSmokeTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun exampleSeedRunsAutonomouslyAndIsLogged() {
        val core = UniversalCore(context)
        core.killSwitch.setAutonomous(true)
        core.seeds.installExampleSeed()
        core.executor.scanAndRun(System.currentTimeMillis())
        val note = File(context.filesDir, "notes/hello.txt")
        assertTrue(note.readText().contains("Written by the example seed."))
        assertTrue(note.readText().contains("bits_per_weight"))
        val last = core.actionLog.tail(5)
        assertTrue(last.any { it.source == "seed:org.universalai.example-notes" && it.action == "nexus" && it.status == "ok" })
    }

    @Test fun javascriptAndNexusRunOnArt() {
        val core = UniversalCore(context)
        core.killSwitch.setAutonomous(true)
        val outs = core.executor.runActions(ActionParser.parseScript("""[
            {"type":"run_js","code":"var r = JSON.parse(ua.run(JSON.stringify({type:'log',message:'hi'}))); r + '|' + (6*7)"},
            {"type":"nexus","tool":"ip_header","hex":"45 00 00 3c 1c 46 40 00 40 06 ?? ?? c0 a8 01 14 0a 00 00 05"}
        ]"""), "test")
        assertEquals(listOf(true, true), outs.map { it.ok })
        assertTrue(outs[0].result.toString().contains("hi|42"))
        assertTrue(outs[1].result.toString().contains("192.168.1.20"))
    }
}
