package ai.universal.runtime

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.DisplayMetrics
import android.view.WindowManager
import ai.universal.core.game.Frame
import ai.universal.core.game.GameController
import ai.universal.core.game.Stroke

/**
 * GameController backed by [GameControlService] (gestures, global actions, node tree,
 * Android 11+ screenshots) and [ScreenCaptureService] (MediaProjection frames).
 * [frameFallback] lets a test supply frames when neither capture source is available.
 */
class AndroidGameController(
    private val context: Context,
    private val frameFallback: ((Int) -> Frame?)? = null,
) : GameController {
    private val app = context.applicationContext

    override fun unavailableReason(): String? = if (GameControlService.instance != null) null else
        if (GameControlService.isEnabledInSettings(app)) "Game Control is switched on but not connected yet; try again in a moment"
        else "Game Control is off: turn on \"Universal AI Game Control\" in Android Settings > Accessibility"

    override val screenWidth: Int get() = realSize(app).first
    override val screenHeight: Int get() = realSize(app).second

    override fun gesture(strokes: List<Stroke>): Boolean =
        GameControlService.instance?.dispatch(strokes) ?: error(unavailableReason() ?: "Game Control is off")

    override fun globalAction(name: String): Boolean =
        GameControlService.instance?.global(name) ?: error(unavailableReason() ?: "Game Control is off")

    override fun captureFrame(maxWidth: Int): Frame? =
        GameControlService.instance?.screenshot(maxWidth)
            ?: ScreenCaptureService.instance?.frame(maxWidth)
            ?: frameFallback?.invoke(maxWidth)

    override fun screenText(maxChars: Int): String? = GameControlService.instance?.dumpTree(maxChars)

    override fun launchApp(packageName: String, activity: String?): Boolean {
        val intent = if (activity != null) {
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName(packageName,
                if (activity.startsWith(".")) packageName + activity else activity))
        } else {
            app.packageManager.getLaunchIntentForPackage(packageName) ?: error("no launchable app with package $packageName")
        }
        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
        return true
    }

    companion object {
        fun realSize(context: Context): Pair<Int, Int> {
            val wm = context.getSystemService(WindowManager::class.java)
            return if (Build.VERSION.SDK_INT >= 30) {
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val m = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(m)
                m.widthPixels to m.heightPixels
            }
        }
    }
}
