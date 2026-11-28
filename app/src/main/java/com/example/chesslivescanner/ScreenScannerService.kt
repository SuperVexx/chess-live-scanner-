package com.example.chesslivescanner

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ScreenScannerService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        private const val CHANNEL_ID = "chess_scanner_channel"
        private const val NOTIF_ID = 1001
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private val httpClient = OkHttpClient()

    private var windowManager: WindowManager? = null
    private var overlayView: OverlayArrowView? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null

    // Default standard starting FEN; updates as best moves are queried
    private var currentFen = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        addOverlayArrow()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    0
                }
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val resultData: Intent? = intent?.getParcelableExtra(EXTRA_RESULT_DATA)

        if (resultCode == -1 || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, resultData)

        setupVirtualDisplay()
        startScannerLoop()

        return START_STICKY
    }

    private fun setupVirtualDisplay() {
        val metrics = DisplayMetrics()
        windowManager?.defaultDisplay?.getRealMetrics(metrics)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "ChessLiveCapture",
            metrics.widthPixels / 2,
            metrics.heightPixels / 2,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null,
            null
        )
    }

    private fun addOverlayArrow() {
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        val view = OverlayArrowView(this)
        overlayView = view
        windowManager?.addView(view, params)
    }

    private fun startScannerLoop() {
        serviceScope.launch {
            while (isActive) {
                fetchBestMoveFromLichess(currentFen)?.let { uciMove ->
                    overlayView?.updateMove(uciMove)
                }
                delay(3500L)
            }
        }
    }

    private suspend fun fetchBestMoveFromLichess(fen: String): String? {
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            try {
                val encodedFen = java.net.URLEncoder.encode(fen, "UTF-8")
                val url = "https://lichess.org/api/cloud-eval?fen=$encodedFen&multiPv=1"
                val request = Request.Builder().url(url).build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext null
                    val body = response.body?.string() ?: return@withContext null
                    val json = JSONObject(body)
                    val pvs = json.optJSONArray("pvs")
                    if (pvs != null && pvs.length() > 0) {
                        val firstPv = pvs.getJSONObject(0)
                        val movesStr = firstPv.optString("moves", "")
                        return@withContext movesStr.split(" ").firstOrNull()
                    }
                    null
                }
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Chess Live Scanner",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Chess Assistant Running")
            .setContentText("Scanning screen & showing best move overlay")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()
    }

    override fun onDestroy() {
        serviceScope.launch { }
        overlayView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
            }
        }
        virtualDisplay?.release()
        mediaProjection?.stop()
        super.onDestroy()
    }

    private class OverlayArrowView(context: Context) : View(context) {
        private var currentMove: String = "e2e4"

        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 0, 220, 130)
            strokeWidth = 14f
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(225, 0, 220, 130)
            style = Paint.Style.FILL
        }

        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            isFakeBoldText = true
        }

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(180, 20, 24, 30)
            style = Paint.Style.FILL
        }

        fun updateMove(uci: String) {
            if (uci.length >= 4) {
                currentMove = uci
                invalidate()
            }
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            setMeasuredDimension(360, 360)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 32f, 32f, bgPaint)

            val fromCoord = uciToPoint(currentMove.substring(0, 2), width.toFloat(), height.toFloat())
            val toCoord = uciToPoint(currentMove.substring(2, 4), width.toFloat(), height.toFloat())

            canvas.drawLine(fromCoord.first, fromCoord.second, toCoord.first, toCoord.second, linePaint)

            val angle = atan2(
                (toCoord.second - fromCoord.second).toDouble(),
                (toCoord.first - fromCoord.first).toDouble()
            )
            val headLen = 28f
            val spread = Math.PI / 6.0

            val p1x = (toCoord.first - headLen * cos(angle - spread)).toFloat()
            val p1y = (toCoord.second - headLen * sin(angle - spread)).toFloat()
            val p2x = (toCoord.first - headLen * cos(angle + spread)).toFloat()
            val p2y = (toCoord.second - headLen * sin(angle + spread)).toFloat()

            val arrowHead = Path().apply {
                moveTo(toCoord.first, toCoord.second)
                lineTo(p1x, p1y)
                lineTo(p2x, p2y)
                close()
            }
            canvas.drawPath(arrowHead, headPaint)
            canvas.drawText("Move: $currentMove", 24f, 44f, textPaint)
        }

        private fun uciToPoint(square: String, w: Float, h: Float): Pair<Float, Float> {
            val fileIndex = (square[0].lowercaseChar() - 'a').coerceIn(0, 7)
            val rankIndex = (square[1] - '1').coerceIn(0, 7)
            val pad = 64f
            val usableW = w - pad * 2
            val usableH = h - pad * 2 - 24f
            val x = pad + (fileIndex / 7f) * usableW
            val y = pad + 24f + ((7 - rankIndex) / 7f) * usableH
            return Pair(x, y)
        }
    }
}
