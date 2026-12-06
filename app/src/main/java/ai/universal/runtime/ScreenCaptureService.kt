package ai.universal.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import ai.universal.core.game.Frame

/**
 * MediaProjection screen capture. Android asks the user for consent every session; after
 * consent this foreground service mirrors the screen into a small ImageReader and keeps the
 * newest frame. Used when accessibility screenshots aren't available (Android 8-10).
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    @Volatile private var last: Bitmap? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Screen capture", NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, CHANNEL).setContentTitle("Universal AI is capturing the screen")
            .setContentText("Used by game control. Stop it from the app or the notification shade.")
            .setSmallIcon(android.R.drawable.ic_menu_camera).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (data == null) { stopSelf(); return START_NOT_STICKY }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = mpm.getMediaProjection(code, data) ?: run { stopSelf(); return START_NOT_STICKY }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, Handler(Looper.getMainLooper()))

        val metrics = resources.displayMetrics
        val (sw, sh) = AndroidGameController.realSize(this)
        val scale = minOf(1f, 720f / sw)
        val w = maxOf(1, (sw * scale).toInt()); val h = maxOf(1, (sh * scale).toInt())
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        display = mp.createVirtualDisplay("universal-ai-capture", w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
        instance = this
        return START_NOT_STICKY
    }

    fun frame(maxWidth: Int): Frame? {
        val r = reader ?: return null
        r.acquireLatestImage()?.use { img ->
            val plane = img.planes[0]
            val rowPad = plane.rowStride - plane.pixelStride * img.width
            val bmp = Bitmap.createBitmap(img.width + rowPad / plane.pixelStride, img.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(plane.buffer)
            last = Bitmap.createBitmap(bmp, 0, 0, img.width, img.height)
        }
        return last?.let { FrameUtil.fromBitmap(it, maxWidth, "media_projection") }
    }

    override fun onDestroy() {
        instance = null
        display?.release(); reader?.close(); projection?.stop()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "screen_capture"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        @Volatile var instance: ScreenCaptureService? = null

        fun start(context: Context, resultCode: Int, data: Intent) {
            context.startForegroundService(Intent(context, ScreenCaptureService::class.java)
                .putExtra(EXTRA_CODE, resultCode).putExtra(EXTRA_DATA, data))
        }

        fun stop(context: Context) { context.stopService(Intent(context, ScreenCaptureService::class.java)) }
    }
}
