// Copyright (c) 2026 Joshua Almeida
package ai.universal.core.game

/**
 * One captured screen frame, already downscaled. [pixels] are ARGB ints, row-major,
 * [width] x [height]. The frame covers the controller's whole coordinate space
 * ([GameController.screenWidth] x [GameController.screenHeight]).
 */
class Frame(
    val width: Int,
    val height: Int,
    val pixels: IntArray,
    val timestampMs: Long = System.currentTimeMillis(),
    val source: String = "unknown",
    private val encoder: () -> String,
) {
    /** JPEG (or PNG) as base64, encoded lazily: only the vision model needs it. */
    val imageBase64: String by lazy(encoder)
    var mimeType: String = "image/jpeg"

    init {
        require(pixels.size == width * height) { "pixels must be width*height" }
    }
}

/** One finger's path: points in controller pixels, starting at [startMs] and lasting [durationMs]. */
data class Stroke(val points: List<Pair<Float, Float>>, val startMs: Long, val durationMs: Long)

/**
 * The phone-side half of game control. On Android this is backed by an
 * AccessibilityService (gestures, global actions, node tree, screenshots on API 30+)
 * and MediaProjection (screen frames). Coordinates are pixels in the controller's
 * space; the executor converts the model's normalised 0..1 coordinates to it.
 */
interface GameController {
    /** Why control isn't possible right now, or null when it is. */
    fun unavailableReason(): String?
    val screenWidth: Int
    val screenHeight: Int

    /** Dispatch one gesture made of up to 10-20 strokes. Returns true when the system completed it. */
    fun gesture(strokes: List<Stroke>): Boolean

    /** back, home, recents, notifications, quick_settings, power_dialog, lock_screen. */
    fun globalAction(name: String): Boolean

    /** Latest frame downscaled to at most [maxWidth] wide, or null with no capture source. */
    fun captureFrame(maxWidth: Int): Frame?

    /** Text dump of the current window's accessibility node tree, if available. */
    fun screenText(maxChars: Int = 4000): String?

    /** Start an app by package name, optionally a specific activity. */
    fun launchApp(packageName: String, activity: String?): Boolean

    /** Wait about [frames] display frames (60 Hz). */
    fun waitFrames(frames: Int) {
        Thread.sleep((frames.coerceIn(0, 600) * 1000L / 60))
    }
}
