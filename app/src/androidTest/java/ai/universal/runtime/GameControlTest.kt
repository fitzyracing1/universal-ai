package ai.universal.runtime

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ai.universal.core.exec.ActionParser
import ai.universal.core.game.Frame
import ai.universal.core.game.GameController
import ai.universal.core.game.Stroke
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end game_loop tests against the built-in TargetGameActivity, with a scripted
 * (no-LLM) colour policy. Results are printed to logcat with tag UAGameTest.
 */
@RunWith(AndroidJUnit4::class)
class GameControlTest {
    private val instr = InstrumentationRegistry.getInstrumentation()
    private val context = instr.targetContext
    private val loop = """[{"type":"game_loop","policy":"tap_color","color":"#ff1744","max_steps":12,"rate_hz":1}]"""

    /** Draws the activity's window into a bitmap: the frame source when no screenshot API is used. */
    private fun drawFrame(activity: Activity, maxWidth: Int): Frame? {
        var frame: Frame? = null
        instr.runOnMainSync {
            val v = activity.window.decorView
            if (v.width > 0) {
                val bmp = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
                v.draw(Canvas(bmp))
                frame = FrameUtil.fromBitmap(bmp, maxWidth, "in_app_draw")
            }
        }
        return frame
    }

    /** In-app injection: frames drawn from the window, taps sent with Instrumentation.sendPointerSync. */
    inner class InAppController(private val activity: Activity) : GameController {
        private val loc = IntArray(2).also { a -> instr.runOnMainSync { activity.window.decorView.getLocationOnScreen(a) } }
        override fun unavailableReason(): String? = null
        override val screenWidth get() = activity.window.decorView.width
        override val screenHeight get() = activity.window.decorView.height
        override fun gesture(strokes: List<Stroke>): Boolean {
            for (s in strokes) {
                val down = SystemClock.uptimeMillis()
                val (x0, y0) = s.points.first()
                instr.sendPointerSync(MotionEvent.obtain(down, down, MotionEvent.ACTION_DOWN, x0 + loc[0], y0 + loc[1], 0))
                for ((x, y) in s.points.drop(1)) {
                    instr.sendPointerSync(MotionEvent.obtain(down, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x + loc[0], y + loc[1], 0))
                }
                val (xe, ye) = s.points.last()
                instr.sendPointerSync(MotionEvent.obtain(down, down + s.durationMs, MotionEvent.ACTION_UP, xe + loc[0], ye + loc[1], 0))
            }
            return true
        }
        override fun globalAction(name: String): Boolean =
            if (name == "back") { instr.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK); true } else false
        override fun captureFrame(maxWidth: Int): Frame? = drawFrame(activity, maxWidth)
        override fun screenText(maxChars: Int): String? = null
        override fun launchApp(packageName: String, activity: String?) = false
    }

    private fun shell(ua: UiAutomation, cmd: String): String =
        ua.executeShellCommand(cmd).let { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes().decodeToString() }
        }

    @After fun disableService() {
        runCatching {
            val ua = instr.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            shell(ua, "settings delete secure enabled_accessibility_services")
        }
    }

    @Test fun scriptedLoopScoresWithInAppInjection() {
        val core = UniversalCore(context)
        core.killSwitch.setAutonomous(true)
        ActivityScenario.launch(TargetGameActivity::class.java).use { scenario ->
            var activity: Activity? = null
            scenario.onActivity { activity = it }
            instr.waitForIdleSync()
            Thread.sleep(500)
            core.executor.gameController = InAppController(activity!!)
            val o = core.executor.runActions(ActionParser.parseScript(loop), "test:in_app").single()
            Log.i(TAG, "in-app loop: ok=${o.ok} result=${o.result} error=${o.error} score=${TargetGameActivity.score} taps=${TargetGameActivity.taps}")
            assertTrue(o.error, o.ok)
            assertTrue("score was ${TargetGameActivity.score}", TargetGameActivity.score >= 3)
            val log = core.actionLog.tail(200)
            assertTrue(log.any { it.action == "game_step" && it.source == "test:in_app/game_loop:tap_color" })
            assertTrue(log.any { it.action == "tap" && it.status == "ok" })
        }
    }

    /**
     * The real path: enable GameControlService with `settings put secure` (the instrumentation's
     * shell identity may write secure settings), launch the game with launch_app, and play it with
     * accessibility gestures. Frames come from takeScreenshot (API 30+); if the emulator's screenshot
     * call fails, frames fall back to drawing the window, but taps still go through dispatchGesture.
     */
    @Test fun scriptedLoopScoresThroughAccessibilityService() {
        val ua = instr.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val component = GameControlService.component(context).flattenToString()
        shell(ua, "settings put secure enabled_accessibility_services $component")
        shell(ua, "settings put secure accessibility_enabled 1")
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (GameControlService.instance == null && SystemClock.uptimeMillis() < deadline) Thread.sleep(250)
        Log.i(TAG, "accessibility service connected=${GameControlService.instance != null} enabled=${shell(ua, "settings get secure enabled_accessibility_services").trim()}")
        assumeTrue("GameControlService did not connect on this emulator", GameControlService.instance != null)

        val core = UniversalCore(context)
        core.killSwitch.setAutonomous(true)
        val sources = mutableListOf<String>()
        core.executor.gameController = AndroidGameController(context) { w ->
            TargetGameActivity.current?.get()?.let { drawFrame(it, w) }
        }
        val o = core.executor.runActions(ActionParser.parseScript("""[
            {"type":"launch_app","package":"${context.packageName}","activity":"${TargetGameActivity::class.java.name}"},
            {"type":"sleep","ms":2000},
            {"type":"screenshot","max_width":256}
        ]"""), "test:a11y")
        Log.i(TAG, "launch+screenshot: ${o.map { "${it.action.type}=${it.ok} ${it.error ?: ""}" }} shot=${o.last().result} lastError=${GameControlService.lastError}")
        assertTrue(o[0].error, o[0].ok)
        val loopOut = core.executor.runActions(ActionParser.parseScript(loop), "test:a11y").single()
        core.actionLog.tail(100).filter { it.action == "game_step" }.forEach {
            sources += (it.inputs.jsonObject["frame_source"]?.jsonPrimitive?.content ?: "?")
        }
        Log.i(TAG, "a11y loop: ok=${loopOut.ok} result=${loopOut.result} error=${loopOut.error} score=${TargetGameActivity.score} taps=${TargetGameActivity.taps} frame_sources=${sources.distinct()}")
        assertTrue(loopOut.error, loopOut.ok)
        assertTrue("score was ${TargetGameActivity.score}", TargetGameActivity.score >= 3)
        // The back key also goes through the service.
        val back = core.executor.runActions(ActionParser.parseScript("""[{"type":"key","name":"back"}]"""), "test:a11y").single()
        assertTrue(back.error, back.ok)
    }

    companion object { const val TAG = "UAGameTest" }
}
