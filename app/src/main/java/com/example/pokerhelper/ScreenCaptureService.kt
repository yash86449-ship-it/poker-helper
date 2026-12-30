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

        fun detectSuitFromRankBox(left: Int, top: Int, right: Int, bottom: Int): Char? {
            synchronized(bitmapLock) {
                val bmp = latestBitmap ?: return null
                if (bmp.isRecycled) return null

                // Step 1: Strict Red vs Black check on the rank text itself
                val startX = left.coerceIn(0, bmp.width - 1)
                val endX = right.coerceIn(0, bmp.width)
                val startY = top.coerceIn(0, bmp.height - 1)
                val endY = bottom.coerceIn(0, bmp.height)

                var redCount = 0
                for (y in startY until endY) {
                    for (x in startX until endX) {
                        val p = bmp.getPixel(x, y)
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        if (r > 160 && (r - g) > 60 && (r - b) > 50) {
                            redCount++
                        }
                    }
                }
                val isRedSuit = redCount >= 4

                // Step 2: Scan the suit icon directly below the rank
                val rankHeight = (bottom - top).coerceAtLeast(16)
                val iconTop = (bottom + 4).coerceIn(0, bmp.height - 1)
                val iconBottom = (bottom + (rankHeight * 1.45f).toInt()).coerceIn(iconTop + 1, bmp.height)
                val iconLeft = (left - 6).coerceIn(0, bmp.width - 1)
                val iconRight = (right + 6).coerceIn(iconLeft + 1, bmp.width)

                var minX = Int.MAX_VALUE
                var maxX = Int.MIN_VALUE
                var minY = Int.MAX_VALUE
                var maxY = Int.MIN_VALUE

                for (y in iconTop until iconBottom) {
                    for (x in iconLeft until iconRight) {
                        val p = bmp.getPixel(x, y)
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        val matches = if (isRedSuit) {
                            r > 155 && (r - g) > 55 && (r - b) > 40
                        } else {
                            r < 85 && g < 90 && b < 100
                        }
                        if (matches) {
                            if (x < minX) minX = x
                            if (x > maxX) maxX = x
                            if (y < minY) minY = y
                            if (y > maxY) maxY = y
                        }
                    }
                }

                if (minX == Int.MAX_VALUE || maxX <= minX || maxY <= minY) {
                    return if (isRedSuit) 'H' else 'S'
                }

                val w = (maxX - minX).coerceAtLeast(1)
                val h = (maxY - minY).coerceAtLeast(1)

                // Helper to count filled pixels on a single horizontal row
                fun rowFillCount(rowY: Int): Int {
                    val y = rowY.coerceIn(0, bmp.height - 1)
                    var count = 0
                    for (x in minX..maxX) {
                        val p = bmp.getPixel(x, y)
                        val r = Color.red(p)
                        val g = Color.green(p)
                        val b = Color.blue(p)
                        val matches = if (isRedSuit) {
                            r > 155 && (r - g) > 55 && (r - b) > 40
                        } else {
                            r < 85 && g < 90 && b < 100
                        }
                        if (matches) count++
                    }
                    return count
                }

                // Sample thin slices at 15% (top), 50% (middle), and 82% (bottom)
                val topRowFill = rowFillCount(minY + (h * 0.15f).toInt()).toFloat() / w.toFloat()
                val midRowFill = rowFillCount(minY + (h * 0.50f).toInt()).toFloat() / w.toFloat()
                val botRowFill = rowFillCount(minY + (h * 0.82f).toInt()).toFloat() / w.toFloat()

                return if (isRedSuit) {
                    // At 15% down: Heart is wide (> 0.55 of full width); Diamond is a sharp point (< 0.45)
                    if (topRowFill >= 0.48f) 'H' else 'D'
                } else {
                    // At 15% down: Club's rounded top lobe is noticeably wider than Spade's sharp point
                    // Also Club has a wider base/stem ratio at 82% down
                    if (topRowFill >= 0.40f || (botRowFill >= 0.35f && midRowFill < 0.78f)) 'C' else 'S'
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
