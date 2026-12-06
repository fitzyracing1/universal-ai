package ai.universal.runtime

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import java.lang.ref.WeakReference
import kotlin.random.Random

/**
 * A tiny built-in test game: tap the moving red target, the score goes up. It exists so
 * game_loop can be tested end to end without third-party games. Target colour #FF1744.
 */
class TargetGameActivity : Activity() {
    lateinit var view: GameView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        score = 0
        view = GameView(this)
        setContentView(view)
        current = WeakReference(this)
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        super.onDestroy()
    }

    class GameView(context: Context) : View(context) {
        private val bg = Color.rgb(16, 24, 32)
        private val target = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = TARGET_COLOR }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 56f }
        private val handler = Handler(Looper.getMainLooper())
        private val rng = Random(42)
        var tx = -1f; var ty = -1f
        val radius: Float get() = 0.09f * minOf(width, height)
        private val mover = object : Runnable {
            override fun run() { moveTarget(); handler.postDelayed(this, MOVE_EVERY_MS) }
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); handler.postDelayed(mover, MOVE_EVERY_MS) }
        override fun onDetachedFromWindow() { handler.removeCallbacks(mover); super.onDetachedFromWindow() }

        fun moveTarget() {
            if (width == 0) return
            val r = radius
            tx = r + rng.nextFloat() * (width - 2 * r)
            ty = height * 0.2f + rng.nextFloat() * (height * 0.6f)   // stay clear of system bars
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (tx < 0) moveTarget()
            canvas.drawColor(bg)
            canvas.drawCircle(tx, ty, radius, target)
            canvas.drawText("Score: $score   Taps: $taps", 40f, height * 0.12f, text)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                taps++
                val dx = e.x - tx; val dy = e.y - ty
                if (dx * dx + dy * dy <= (radius * 1.3f) * (radius * 1.3f)) {
                    score++
                    handler.removeCallbacks(mover)
                    moveTarget()
                    handler.postDelayed(mover, MOVE_EVERY_MS)
                }
                invalidate()
            }
            return true
        }
    }

    companion object {
        val TARGET_COLOR: Int = Color.rgb(255, 23, 68)
        const val MOVE_EVERY_MS = 3000L
        @Volatile var score = 0
        @Volatile var taps = 0
        @Volatile var current: WeakReference<TargetGameActivity>? = null
    }
}
