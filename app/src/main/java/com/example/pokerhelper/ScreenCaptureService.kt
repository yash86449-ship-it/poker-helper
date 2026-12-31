package com.example.pokerhelper

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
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
import android.util.DisplayMetrics
import android.view.WindowManager

class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val handler = Handler(Looper.getMainLooper())
    private var lastFrameTime = 0L

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "poker_capture_channel"
        private val bitmapLock = Any()

        @Volatile
        var latestBitmap: Bitmap? = null

        @Volatile
        var isCapturing: Boolean = false

        @Volatile
        var lastDebug: String = ""

        @Volatile
        var lastDebugPerCard = arrayOf("", "", "", "", "")

        fun detectSuitFromRankBox(left: Int, top: Int, right: Int, bottom: Int): Char? {
            synchronized(bitmapLock) {
                val bmp = latestBitmap ?: return null
                if (bmp.isRecycled) return null

                val boxW = (right - left).coerceAtLeast(16)
                val boxH = (bottom - top).coerceAtLeast(16)
                val isFullCardBox = boxH > (boxW * 1.15f)

                // 1. Check Red vs Black on the rank text region
                val rLeft = left.coerceIn(0, bmp.width - 1)
                val rRight = (if (isFullCardBox) left + (boxW * 0.55f).toInt() else right)
                    .coerceIn(rLeft + 1, bmp.width)
                val rTop = top.coerceIn(0, bmp.height - 1)
                val rBottom = (if (isFullCardBox) top + (boxH * 0.35f).toInt() else bottom)
                    .coerceIn(rTop + 1, bmp.height)

                var redCount = 0
                for (y in rTop until rBottom) {
                    for (x in rLeft until rRight) {
                        val p = bmp.getPixel(x, y)
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        if (r > 130 && (r - g) > 40 && (r - b) > 30) {
                            redCount++
                        }
                    }
                }
                val isRedSuit = redCount >= 2

                // 2. Scan the suit icon area (auto-adjusts for full card box vs rank-only box)
                val scanLeft: Int
                val scanRight: Int
                val scanTop: Int
                val scanBottom: Int

                if (isFullCardBox) {
                    scanLeft = left.coerceIn(0, bmp.width - 1)
                    scanRight = (left + (boxW * 0.50f).toInt()).coerceIn(scanLeft + 1, bmp.width)
                    scanTop = (top + (boxH * 0.45f).toInt()).coerceIn(0, bmp.height - 1)
                    scanBottom = (top + (boxH * 0.76f).toInt()).coerceIn(scanTop + 1, bmp.height)
                } else {
                    scanLeft = (left - (boxW * 0.2f).toInt()).coerceIn(0, bmp.width - 1)
                    scanRight = (right + (boxW * 0.2f).toInt()).coerceIn(scanLeft + 1, bmp.width)
                    scanTop = bottom.coerceIn(0, bmp.height - 1)
                    scanBottom = (bottom + (boxH * 1.35f).toInt()).coerceIn(scanTop + 1, bmp.height)
                }

                fun isSuitColor(p: Int): Boolean {
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    return if (isRedSuit) {
                        r > 140 && (r - g) > 45 && (r - b) > 35
                    } else {
                        r < 85 && g < 90 && b < 100
                    }
                }

                var minX = Int.MAX_VALUE
                var maxX = Int.MIN_VALUE
                var minY = Int.MAX_VALUE
                var maxY = Int.MIN_VALUE

                for (y in scanTop until scanBottom) {
                    for (x in scanLeft until scanRight) {
                        if (isSuitColor(bmp.getPixel(x, y))) {
                            if (x < minX) minX = x
                            if (x > maxX) maxX = x
                            if (y < minY) minY = y
                            if (y > maxY) maxY = y
                        }
                    }
                }

                val colTag = if (isRedSuit) "R($redCount)" else "B($redCount)"

                if (minX == Int.MAX_VALUE || maxX <= minX || maxY <= minY) {
                    lastDebug = "$colTag noIcon"
                    return if (isRedSuit) 'H' else 'S'
                }

                val w = (maxX - minX + 1).coerceAtLeast(1)
                val h = (maxY - minY + 1).coerceAtLeast(1)

                fun rowFillRatio(yNorm: Float): Float {
                    val y = (minY + (h * yNorm).toInt()).coerceIn(0, bmp.height - 1)
                    var count = 0
                    for (x in minX..maxX) {
                        if (isSuitColor(bmp.getPixel(x, y))) count++
                    }
                    return count.toFloat() / w.toFloat()
                }

                val topFill = rowFillRatio(0.22f)
                val midFill = rowFillRatio(0.50f)
                val botFill = rowFillRatio(0.82f)
                val tmRatio = if (midFill > 0f) topFill / midFill else 0f

                lastDebug = "$colTag t=${"%.2f".format(topFill)} m=${"%.2f".format(midFill)} b=${"%.2f".format(botFill)} r=${"%.2f".format(tmRatio)}"

                return if (isRedSuit) {
                    // Heart is wide at top; Diamond tapers sharply at top
                    if (topFill >= 0.68f) 'H' else 'D'
                } else {
                    // Verified on real Stake data: Spades >= 0.77, Clubs <= 0.72
                val isShiftedFrame = (midFill < 0.625f) || (botFill >= 0.33f && topFill >= 0.69f)
                val threshold = if (isShiftedFrame) 0.99f else 0.74f
                if (tmRatio >= threshold) 'S' else 'C'
                    
                    
                    
                    
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode == Activity.RESULT_OK && data != null) {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpManager.getMediaProjection(resultCode, data)

            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    super.onStop()
                    isCapturing = false
                    stopSelf()
                }
            }, handler)

            startCapture()
        } else {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Poker Screen Capture",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Poker Helper Active")
                .setContentText("Reading card suits on screen...")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Poker Helper Active")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                101,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(101, notification)
        }
    }

    private fun startCapture() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "PokerCapture",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, handler
        )

        isCapturing = true
        imageReader?.setOnImageAvailableListener({ reader ->
            val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()
            if (now - lastFrameTime < 150L) {
                image.close()
                return@setOnImageAvailableListener
            }
            lastFrameTime = now

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width

                val tempBmp = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                tempBmp.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(tempBmp, 0, 0, width, height)
                tempBmp.recycle()

                synchronized(bitmapLock) {
                    val old = latestBitmap
                    latestBitmap = cropped
                    if (old != null && old != cropped && !old.isRecycled) {
                        old.recycle()
                    }
                }
            } catch (_: Throwable) {
            } finally {
                image.close()
            }
        }, handler)
    }

    override fun onDestroy() {
        isCapturing = false
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        synchronized(bitmapLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        super.onDestroy()
    }
}
