package ai.universal.runtime

import android.graphics.Bitmap
import android.util.Base64
import ai.universal.core.game.Frame
import java.io.ByteArrayOutputStream

/** Bitmap -> downscaled core Frame (ARGB pixels + lazily encoded JPEG). */
object FrameUtil {
    fun fromBitmap(src: Bitmap, maxWidth: Int, source: String): Frame {
        val soft = if (src.config == Bitmap.Config.HARDWARE || src.config != Bitmap.Config.ARGB_8888) src.copy(Bitmap.Config.ARGB_8888, false) else src
        val scale = minOf(1f, maxWidth.toFloat() / soft.width)
        val w = maxOf(1, (soft.width * scale).toInt())
        val h = maxOf(1, (soft.height * scale).toInt())
        val small = if (w == soft.width && h == soft.height) soft else Bitmap.createScaledBitmap(soft, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        return Frame(w, h, px, System.currentTimeMillis(), source) {
            val out = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, 70, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    }
}
