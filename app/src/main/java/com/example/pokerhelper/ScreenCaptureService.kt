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

                // Step 2: Find the WHITE card interior just below the rank text,
                // then scan ONLY the suit icon inside that white area (avoids dark page background!)
                val rankHeight = (bottom - top).coerceAtLeast(16)
                val rankWidth = (right - left).coerceAtLeast(16)
                val scanLeft = (left - 2).coerceIn(0, bmp.width - 1)
                val scanRight = (right + 2).coerceIn(scanLeft + 1, bmp.width)
                val scanTop = (bottom - (rankHeight * 0.05f).toInt()).coerceIn(0, bmp.height - 1)
                val scanBottom = (bottom + (rankHeight * 1.15f).toInt()).coerceIn(scanTop + 1, bmp.height)

                fun isSuitColor(p: Int): Boolean {
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    return if (isRedSuit) {
                        r > 155 && (r - g) > 55 && (r - b) > 40
                    } else {
                        r < 75 && g < 80 && b < 90
                    }
                }

                // First find the vertical range of the suit icon by counting matching pixels per row
                // Only accept rows that are NOT solid dark background (must be < 85% of scan width)
                val scanW = (scanRight - scanLeft).coerceAtLeast(1)
                var minY = Int.MAX_VALUE
                var maxY = Int.MIN_VALUE
                var minX = Int.MAX_VALUE
                var maxX = Int.MIN_VALUE

                for (y in scanTop until scanBottom) {
                    var rowCount = 0
                    var rowMinX = Int.MAX_VALUE
                    var rowMaxX = Int.MIN_VALUE
                    for (x in scanLeft until scanRight) {
                        if (isSuitColor(bmp.getPixel(x, y))) {
                            rowCount++
                            if (x < rowMinX) rowMinX = x
                            if (x > rowMaxX) rowMaxX = x
                        }
                    }
                    // Ignore empty rows and solid dark background/border rows
                    if (rowCount >= 2 && rowCount < (scanW * 0.85f).toInt()) {
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                        if (rowMinX < minX) minX = rowMinX
                        if (rowMaxX > maxX) maxX = rowMaxX
                    }
                }

                if (minX == Int.MAX_VALUE || maxX <= minX || maxY <= minY) {
                    lastDebug = "noIcon"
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

                val topFill = rowFillRatio(0.18f)
                val midFill = rowFillRatio(0.50f)
                val botFill = rowFillRatio(0.82f)

                lastDebug = "${w}x${h} t=${"%.2f".format(topFill)} m=${"%.2f".format(midFill)} b=${"%.2f".format(botFill)}"

                return if (isRedSuit) {
                    // Heart is wide at the top (two lobes); Diamond is a sharp narrow point
                    if (topFill >= 0.48f) 'H' else 'D'
                } else {
                    // Club has a rounded wide top lobe; Spade is a sharp narrow point
                    if (topFill >= 0.42f || botFill >= 0.38f) 'C' else 'S'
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
