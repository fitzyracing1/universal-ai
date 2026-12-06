package ai.universal.runtime

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import ai.universal.core.game.Frame
import ai.universal.core.game.Stroke
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * The game-control AccessibilityService. The user enables it once in Android Settings >
 * Accessibility. It performs gestures with dispatchGesture, global actions (back, home,
 * recents...), dumps the node tree as text, and takes screenshots on Android 11+.
 * It never decides anything itself: the AutonomousExecutor drives it and logs every action.
 */
class GameControlService : AccessibilityService() {
    private val shotExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var lastShotAt = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        shotExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    /** Dispatch a gesture and wait (off the main thread) until the system completes or cancels it. */
    fun dispatch(strokes: List<Stroke>): Boolean {
        val b = GestureDescription.Builder()
        var end = 0L
        for (s in strokes.take(GestureDescription.getMaxStrokeCount())) {
            val path = Path()
            val (x0, y0) = s.points.first()
            path.moveTo(x0.coerceAtLeast(0f), y0.coerceAtLeast(0f))
            for ((x, y) in s.points.drop(1)) path.lineTo(x.coerceAtLeast(0f), y.coerceAtLeast(0f))
            b.addStroke(GestureDescription.StrokeDescription(path, s.startMs, s.durationMs.coerceAtLeast(1)))
            end = maxOf(end, s.startMs + s.durationMs)
        }
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val sent = dispatchGesture(b.build(), object : GestureResultCallback() {
            override fun onCompleted(g: GestureDescription?) { ok.set(true); latch.countDown() }
            override fun onCancelled(g: GestureDescription?) { latch.countDown() }
        }, null)
        if (!sent) return false
        latch.await(end + 3000, TimeUnit.MILLISECONDS)
        return ok.get()
    }

    fun global(name: String): Boolean {
        val id = when (name.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return false
            else -> return false
        }
        return performGlobalAction(id)
    }

    /** Screenshot through the accessibility API (Android 11+). Android rate-limits this call. */
    fun screenshot(maxWidth: Int): Frame? {
        if (Build.VERSION.SDK_INT < 30) return null
        val minGap = if (Build.VERSION.SDK_INT >= 34) 340L else 1050L
        val wait = lastShotAt + minGap - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        val latch = CountDownLatch(1)
        val result = AtomicReference<Frame?>(null)
        lastShotAt = System.currentTimeMillis()
        takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(shot: ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(shot.hardwareBuffer, shot.colorSpace)
                    if (hw != null) result.set(FrameUtil.fromBitmap(hw, maxWidth, "accessibility_screenshot"))
                } finally {
                    shot.hardwareBuffer.close()
                    latch.countDown()
                }
            }
            override fun onFailure(errorCode: Int) { lastError = "takeScreenshot error $errorCode"; latch.countDown() }
        })
        latch.await(5, TimeUnit.SECONDS)
        return result.get()
    }

    /** Compact text dump of the active window's node tree (class, text, id, bounds, clickable). */
    fun dumpTree(maxChars: Int): String? {
        val root = rootInActiveWindow ?: return null
        val sb = StringBuilder()
        val r = Rect()
        fun walk(n: AccessibilityNodeInfo, depth: Int) {
            if (sb.length > maxChars || depth > 25) return
            n.getBoundsInScreen(r)
            val label = listOfNotNull(n.text?.toString()?.takeIf { it.isNotBlank() }?.let { "\"${it.take(80)}\"" },
                n.contentDescription?.toString()?.takeIf { it.isNotBlank() }?.let { "desc=\"${it.take(60)}\"" },
                n.viewIdResourceName?.substringAfter(":id/")?.let { "id=$it" }).joinToString(" ")
            if (label.isNotEmpty() || n.isClickable) {
                sb.append("  ".repeat(depth.coerceAtMost(8))).append(n.className?.toString()?.substringAfterLast('.') ?: "View")
                    .append(' ').append(label).append(" [${r.left},${r.top},${r.right},${r.bottom}]")
                if (n.isClickable) sb.append(" clickable")
                sb.append('\n')
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        return sb.toString().take(maxChars)
    }

    companion object {
        @Volatile var instance: GameControlService? = null
        @Volatile var lastError: String? = null

        fun component(context: Context) = ComponentName(context, GameControlService::class.java)

        /** True when the user has switched the service on in Settings (it may still be binding). */
        fun isEnabledInSettings(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = component(context)
            return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
        }
    }
}
