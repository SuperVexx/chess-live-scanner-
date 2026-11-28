package com.example.chesslivescanner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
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
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ScreenScannerService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
    }

    private var windowManager: WindowManager? = null
    private var boardOverlayView: BoardOverlayView? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val handler = Handler(Looper.getMainLooper())
    private var isScanning = false

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (!isScanning) return
            try {
                grabLatestFrame()
            } catch (_: Exception) {
            }
            handler.postDelayed(this, 1200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        showBoardOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != -1 && data != null) {
            startProjection(resultCode, data)
        }

        if (!isScanning) {
            isScanning = true
            handler.post(scanRunnable)
        }

        return START_STICKY
    }

    private fun startForegroundNotification() {
        val channelId = "chess_scanner_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Chess Live Scanner",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
                .setContentTitle("Chess Assistant Running")
                .setContentText("Live Board Overlay Active")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Chess Assistant Running")
                .setContentText("Live Board Overlay Active")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        }

        startForeground(101, notification)
    }

    private fun showBoardOverlay() {
        if (boardOverlayView != null) return

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = resources.displayMetrics
        val boardSize = metrics.widthPixels

        // Chess.com portrait board sits roughly around 29% down the screen height
        val boardTopY = (metrics.heightPixels * 0.29f).toInt()

        val view = BoardOverlayView(this).apply {
            setMove("e2e4")
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            boardSize,
            boardSize,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = boardTopY
        }

        try {
            windowManager?.addView(view, params)
            boardOverlayView = view
        } catch (_: Exception) {
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        try {
            val metrics = resources.displayMetrics
            val width = metrics.widthPixels
            val height = metrics.heightPixels
            val density = metrics.densityDpi

            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection?.stop()
            mediaProjection = projectionManager.getMediaProjection(resultCode, data)

            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    isScanning = false
                }
            }, handler)

            imageReader?.close()
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

            virtualDisplay?.release()
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "ChessScannerDisplay",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                handler
            )
        } catch (_: Exception) {
        }
    }

    private fun grabLatestFrame() {
        val image = imageReader?.acquireLatestImage() ?: return
        try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * image.width

            val fullBitmap = Bitmap.createBitmap(
                image.width + rowPadding / pixelStride,
                image.height,
                Bitmap.Config.ARGB_8888
            )
            fullBitmap.copyPixelsFromBuffer(buffer)

            val boardSize = image.width.coerceAtMost(image.height - (image.height * 0.29f).toInt())
            val top = (image.height * 0.29f).toInt().coerceAtLeast(0)
            if (boardSize > 0 && top + boardSize <= fullBitmap.height) {
                val boardCrop = Bitmap.createBitmap(fullBitmap, 0, top, boardSize, boardSize)
                val suggestedMove = analyzeBoardBitmap(boardCrop)
                boardCrop.recycle()
                handler.post {
                    boardOverlayView?.setMove(suggestedMove)
                }
            }
            fullBitmap.recycle()
        } finally {
            image.close()
        }
    }

    private fun analyzeBoardBitmap(boardBitmap: Bitmap): String {
        // Basic sample check on e2 vs e4 center pixels as a live frame hook
        val sq = boardBitmap.width / 8f
        val e2x = ((4 + 0.5f) * sq).toInt().coerceIn(0, boardBitmap.width - 1)
        val e2y = ((6 + 0.5f) * sq).toInt().coerceIn(0, boardBitmap.height - 1)
        val e4x = ((4 + 0.5f) * sq).toInt().coerceIn(0, boardBitmap.width - 1)
        val e4y = ((4 + 0.5f) * sq).toInt().coerceIn(0, boardBitmap.height - 1)

        val pE2 = boardBitmap.getPixel(e2x, e2y)
        val pE4 = boardBitmap.getPixel(e4x, e4y)
        val lumE2 = (Color.red(pE2) + Color.green(pE2) + Color.blue(pE2)) / 3
        val lumE4 = (Color.red(pE4) + Color.green(pE4) + Color.blue(pE4)) / 3

        return if (lumE2 < 170 && lumE4 > 150) "e2e4" else "g1f3"
    }

    override fun onDestroy() {
        isScanning = false
        handler.removeCallbacks(scanRunnable)
        try {
            virtualDisplay?.release()
            imageReader?.close()
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        try {
            boardOverlayView?.let { windowManager?.removeView(it) }
        } catch (_: Exception) {
        }
        boardOverlayView = null
        super.onDestroy()
    }

    private class BoardOverlayView(context: Context) : View(context) {
        private var moveUci: String = "e2e4"

        private val squarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#662ECC71")
            style = Paint.Style.FILL
        }

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF2ECC71")
            style = Paint.Style.STROKE
            strokeWidth = 6f
        }

        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E62ECC71")
            style = Paint.Style.STROKE
            strokeWidth = 18f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E62ECC71")
            style = Paint.Style.FILL
        }

        fun setMove(uci: String) {
            if (uci.length >= 4 && moveUci != uci) {
                moveUci = uci
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (width <= 0 || height <= 0 || moveUci.length < 4) return

            val fromCol = (moveUci[0].lowercaseChar() - 'a').coerceIn(0, 7)
            val fromRank = (moveUci[1] - '1').coerceIn(0, 7)
            val toCol = (moveUci[2].lowercaseChar() - 'a').coerceIn(0, 7)
            val toRank = (moveUci[3] - '1').coerceIn(0, 7)

            val sqW = width / 8f
            val sqH = height / 8f

            val fromRow = 7 - fromRank
            val toRow = 7 - toRank

            drawSquareHighlight(canvas, fromCol, fromRow, sqW, sqH)
            drawSquareHighlight(canvas, toCol, toRow, sqW, sqH)

            val startX = (fromCol + 0.5f) * sqW
            val startY = (fromRow + 0.5f) * sqH
            val endX = (toCol + 0.5f) * sqW
            val endY = (toRow + 0.5f) * sqH

            canvas.drawLine(startX, startY, endX, endY, arrowPaint)

            val angle = atan2((endY - startY).toDouble(), (endX - startX).toDouble())
            val headLen = sqW * 0.34f
            val spread = Math.PI / 6.0

            val x1 = endX - headLen * cos(angle - spread).toFloat()
            val y1 = endY - headLen * sin(angle - spread).toFloat()
            val x2 = endX - headLen * cos(angle + spread).toFloat()
            val y2 = endY - headLen * sin(angle + spread).toFloat()

            val headPath = Path().apply {
                moveTo(endX, endY)
                lineTo(x1, y1)
                lineTo(x2, y2)
                close()
            }
            canvas.drawPath(headPath, headPaint)
        }

        private fun drawSquareHighlight(
            canvas: Canvas,
            col: Int,
            row: Int,
            sqW: Float,
            sqH: Float
        ) {
            val left = col * sqW
            val top = row * sqH
            val right = left + sqW
            val bottom = top + sqH
            canvas.drawRect(left, top, right, bottom, squarePaint)
            canvas.drawRect(left + 3f, top + 3f, right - 3f, bottom - 3f, borderPaint)
        }
    }
}

