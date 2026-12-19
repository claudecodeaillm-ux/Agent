package com.depiy.agent

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream

/**
 * MediaProjection 화면 캡처 포그라운드 서비스 (자체 구현).
 * 사용자가 시스템 캡처 동의 창에서 허용해야 시작된다.
 * captureBase64()로 최신 프레임을 JPEG base64로 돌려준다.
 */
class MonoScreenCaptureService : Service() {

    companion object {
        @Volatile var instance: MonoScreenCaptureService? = null
            private set
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "mono_screen"
        private const val NOTIF_ID = 4102
        private const val MAX_SEND_WIDTH = 540
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var latest: Bitmap? = null
    @Volatile private var latestAt = 0L
    @Volatile private var lastRequestAt = 0L
    @Volatile var width = 0
        private set
    @Volatile var height = 0
        private set
    @Volatile var imageWidth = 0
        private set
    @Volatile var imageHeight = 0
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "모노드피 화면 조작", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("모노드피가 화면을 보고 있어요")
            .setContentText("화면 조작 세션 중이에요. 끝나면 앱에서 중지하세요.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra(EXTRA_DATA)
        if (code == Activity.RESULT_OK && data != null && projection == null) {
            val ok = try { startCapture(code, data) } catch (e: Exception) { false }
            if (!ok) {
                // MediaProjection을 얻지 못하면 유령 알림을 남기지 않고 서비스를 닫는다
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun screenSize(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b: Rect = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(metrics)
                metrics.widthPixels to metrics.heightPixels
            }
        } catch (e: Exception) {
            val metrics = resources.displayMetrics
            metrics.widthPixels to metrics.heightPixels
        }
    }

    private fun startCapture(code: Int, data: Intent): Boolean {
        val mpm = getSystemService(MediaProjectionManager::class.java) ?: return false
        val proj = try { mpm.getMediaProjection(code, data) } catch (e: Exception) { null } ?: return false
        projection = proj
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, null)

        val (wPx, hPx) = screenSize()
        if (wPx <= 0 || hPx <= 0) return false
        // 원본 해상도로 받아 두고, 캡처를 요청할 때만 540px 폭으로 줄여 보관한다.
        width = wPx
        height = hPx
        val density = resources.displayMetrics.densityDpi

        thread = HandlerThread("mono-capture").apply { start() }
        handler = Handler(thread!!.looper)
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val image: Image? = try { r.acquireLatestImage() } catch (e: Exception) { null }
            if (image != null) {
                try {
                    val now = System.currentTimeMillis()
                    // 캡처 요청이 들어온 뒤의 첫 프레임만 변환한다.
                    // (프레임마다 비트맵을 만들면 1080p에서 초당 수십 MB를 할당해 느려지고 끊긴다)
                    if (lastRequestAt > latestAt && now - lastRequestAt <= 3000) {
                        val full = imageToBitmap(image)
                        val scaled = scaleDown(full)
                        if (scaled !== full) {
                            try { full.recycle() } catch (e: Exception) {}
                        }
                        latest = scaled
                        imageWidth = scaled.width
                        imageHeight = scaled.height
                        latestAt = System.currentTimeMillis()
                    }
                } catch (e: Exception) {
                    // 프레임 스킵
                } finally {
                    try { image.close() } catch (e: Exception) {}
                }
            }
        }, handler)
        virtualDisplay = proj.createVirtualDisplay(
            "mono-screen", width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
        return virtualDisplay != null
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * width
        val bmp = Bitmap.createBitmap(
            width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888
        )
        bmp.copyPixelsFromBuffer(buffer)
        return if (rowPadding == 0) bmp else {
            val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
            try { bmp.recycle() } catch (e: Exception) {}
            cropped
        }
    }

    private fun scaleDown(bmp: Bitmap): Bitmap {
        if (bmp.width <= MAX_SEND_WIDTH) return bmp
        val h = (bmp.height.toFloat() * MAX_SEND_WIDTH / bmp.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, MAX_SEND_WIDTH, h, true)
    }

    /**
     * 최신 프레임을 최대 가로 540px·품질 65 JPEG base64로 돌려준다. (토큰 절약)
     * 캡처 요청 직후 새 프레임이 들어오면 그 프레임을 쓰고, 화면이 정지 상태라
     * 새 프레임이 없으면 직전 프레임을 돌려준다. 첫 프레임 전이면 잠깐 기다린다.
     */
    fun captureBase64(maxWidth: Int = MAX_SEND_WIDTH, quality: Int = 65): String? {
        val reqAt = System.currentTimeMillis()
        lastRequestAt = reqAt
        val hadFrame = latest != null
        val waitUntil = reqAt + if (hadFrame) 450L else 2500L
        while (System.currentTimeMillis() < waitUntil && latestAt < reqAt) {
            try { Thread.sleep(25) } catch (e: InterruptedException) { break }
        }
        var bmp = latest ?: return null
        if (bmp.width > maxWidth) {
            val h = (bmp.height.toFloat() * maxWidth / bmp.width).toInt().coerceAtLeast(1)
            bmp = Bitmap.createScaledBitmap(bmp, maxWidth, h, true)
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        try { virtualDisplay?.release() } catch (e: Exception) {}
        try { imageReader?.close() } catch (e: Exception) {}
        try { projection?.stop() } catch (e: Exception) {}
        thread?.quitSafely()
        latest = null
        imageWidth = 0
        imageHeight = 0
        super.onDestroy()
    }

    fun stopCapture() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
