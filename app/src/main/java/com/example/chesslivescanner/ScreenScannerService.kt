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
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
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

    private val mainHandler = Handler(Looper.getMainLooper())
    private val networkExecutor = Executors.newSingleThreadExecutor()

    private var isScanning = false
    private var lastFen: String = ""
    private var lastApiQueryTime: Long = 0L

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (!isScanning) return
            try {
                grabLatestFrame()
            } catch (_: Exception) {
            }
            mainHandler.postDelayed(this, 1000L)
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
            mainHandler.post(scanRunnable)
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
                .setContentText("Live Board Scanner Active")
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setContentTitle("Chess Assistant Running")
                .setContentText("Live Board Scanner Active")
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
        val boardTopY = (metrics.heightPixels * 0.29f).toInt()

        val view = BoardOverlayView(this).apply {
            visibility = View.GONE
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
                    mainHandler.post { boardOverlayView?.visibility = View.GONE }
                }
            }, mainHandler)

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
                mainHandler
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

            val top = (image.height * 0.29f).toInt().coerceAtLeast(0)
            val boardSize = image.width.coerceAtMost(image.height - top)

            if (boardSize <= 0 || top + boardSize > fullBitmap.height) {
                fullBitmap.recycle()
                mainHandler.post { boardOverlayView?.visibility = View.GONE }
                return
            }

            val boardCrop = Bitmap.createBitmap(fullBitmap, 0, top, boardSize, boardSize)
            fullBitmap.recycle()

            if (!isChessBoardVisible(boardCrop)) {
                boardCrop.recycle()
                mainHandler.post { boardOverlayView?.visibility = View.GONE }
                return
            }

            val fen = extractApproximateFen(boardCrop)
            boardCrop.recycle()

            val now = System.currentTimeMillis()
            if (fen != lastFen && now - lastApiQueryTime > 1100L) {
                lastFen = fen
                lastApiQueryTime = now
                requestBestMoveForFen(fen)
            } else {
                mainHandler.post { boardOverlayView?.visibility = View.VISIBLE }
            }
        } finally {
            image.close()
        }
    }

    private fun isChessBoardVisible(board: Bitmap): Boolean {
        val sq = board.width / 8f
        var distinctSqColors = 0
        for (r in 0 until 8) {
            val c1 = (r + 0) % 2
            val c2 = (r + 1) % 2
            val p1 = board.getPixel(((c1 + 0.5f) * sq).toInt(), ((r + 0.5f) * sq).toInt())
            val p2 = board.getPixel(((c2 + 0.5f) * sq).toInt(), ((r + 0.5f) * sq).toInt())
            val diff = abs(Color.red(p1) - Color.red(p2)) +
                abs(Color.green(p1) - Color.green(p2)) +
                abs(Color.blue(p1) - Color.blue(p2))
            if (diff > 25) {
                distinctSqColors++
            }
        }
        return distinctSqColors >= 5
    }

    private fun extractApproximateFen(board: Bitmap): String {
        val sq = board.width / 8f
        val rows = ArrayList<String>(8)

        for (r in 0 until 8) {
            var emptyCount = 0
            val sb = StringBuilder()

            for (c in 0 until 8) {
                val baseX = (c * sq).toInt()
                val baseY = (r * sq).toInt()
                val size = max(4, sq.toInt())

                val cornerColor = board.getPixel(
                    (baseX + size * 0.14f).toInt().coerceIn(0, board.width - 1),
                    (baseY + size * 0.14f).toInt().coerceIn(0, board.height - 1)
                )
                val cornerLum = luminance(cornerColor)

                var darkCount = 0
                var brightCount = 0
                var samples = 0

                val offsets = arrayOf(
                    0.35f to 0.35f,
                    0.50f to 0.35f,
                    0.65f to 0.35f,
                    0.35f to 0.50f,
                    0.50f to 0.50f,
                    0.65f to 0.50f,
                    0.40f to 0.65f,
                    0.50f to 0.65f,
                    0.60f to 0.65f
                )

                for ((ox, oy) in offsets) {
                    val px = (baseX + size * ox).toInt().coerceIn(0, board.width - 1)
                    val py = (baseY + size * oy).toInt().coerceIn(0, board.height - 1)
                    val lum = luminance(board.getPixel(px, py))
                    samples++
                    val delta = lum - cornerLum
                    if (delta < -38f) darkCount++
                    if (delta > 38f) brightCount++
                }

                val pieceChar: Char? = when {
                    darkCount >= 3 && darkCount >= brightCount -> {
                        when (r) {
                            0 -> when (c) {
                                0, 7 -> 'r'
                                1, 6 -> 'n'
                                2, 5 -> 'b'
                                3 -> 'q'
                                4 -> 'k'
                                else -> 'p'
                            }
                            1 -> 'p'
                            else -> 'p'
                        }
                    }
                    brightCount >= 3 && brightCount > darkCount -> {
                        when (r) {
                            7 -> when (c) {
                                0, 7 -> 'R'
                                1, 6 -> 'N'
                                2, 5 -> 'B'
                                3 -> 'Q'
                                4 -> 'K'
                                else -> 'P'
                            }
                            6 -> 'P'
                            else -> 'P'
                        }
                    }
                    else -> null
                }

                if (pieceChar == null) {
                    emptyCount++
                } else {
                    if (emptyCount > 0) {
                        sb.append(emptyCount)
                        emptyCount = 0
                    }
                    sb.append(pieceChar)
                }
            }

            if (emptyCount > 0) {
                sb.append(emptyCount)
            }
            rows.add(sb.toString())
        }

        val placement = rows.joinToString("/")
        val turn = inferTurnFromFenPlacement(placement)
        return "$placement $turn KQkq - 0 1"
    }

    private fun inferTurnFromFenPlacement(placement: String): String {
        val ranks = placement.split("/")
        if (ranks.size < 8) return "w"
        // Simple heuristic: if white pawns on rank 2 are mostly gone while rank 4 has white pawn, black to move
        val rank4Expanded = expandFenRank(ranks[4])
        val rank6Expanded = expandFenRank(ranks[6])
        val whiteOnRank6 = rank6Expanded.count { it == 'P' }
        val whiteOnRank4 = rank4Expanded.count { it == 'P' }
        return if (whiteOnRank6 <= 6 && whiteOnRank4 >= 1) "b" else "w"
    }

    private fun expandFenRank(rankStr: String): String {
        val out = StringBuilder()
        for (ch in rankStr) {
            if (ch.isDigit()) {
                repeat(ch.digitToInt()) { out.append('.') }
            } else {
                out.append(ch)
            }
        }
        return out.toString()
    }

    private fun luminance(color: Int): Float {
        return 0.299f * Color.red(color) +
            0.587f * Color.green(color) +
            0.114f * Color.blue(color)
    }

    private fun requestBestMoveForFen(fen: String) {
        networkExecutor.execute {
            val moveFromApi = fetchLichessBestMove(fen)
            val resolvedMove = moveFromApi ?: fallbackMoveFromFen(fen)
            mainHandler.post {
                if (isScanning && boardOverlayView != null) {
                    boardOverlayView?.setMove(resolvedMove)
                    boardOverlayView?.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun fetchLichessBestMove(fen: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val encodedFen = URLEncoder.encode(fen, "UTF-8")
            val url = URL("https://lichess.org/api/cloud-eval?fen=$encodedFen&multiPv=1")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null

            val reader = BufferedReader(InputStreamReader(conn.inputStream))
            val response = reader.readText()
            reader.close()

            val json = JSONObject(response)
            val pvs = json.optJSONArray("pvs") ?: return null
            if (pvs.length() == 0) return null
            val movesStr = pvs.getJSONObject(0).optString("moves", "").trim()
            val firstMove = movesStr.split(" ").firstOrNull()
            if (firstMove != null && firstMove.length >= 4) firstMove else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fallbackMoveFromFen(fen: String): String {
        val parts = fen.split(" ")
        val ranks = parts.firstOrNull()?.split("/") ?: return "e2e4"
        if (ranks.size != 8) return "e2e4"
        val isBlackTurn = parts.getOrNull(1) == "b"

        val boardGrid = Array(8) { r -> expandFenRank(ranks[r]).toCharArray() }
        if (!isBlackTurn) {
            if (boardGrid[6][4] == 'P' && boardGrid[4][4] == '.') return "e2e4"
            if (boardGrid[6][3] == 'P' && boardGrid[4][3] == '.') return "d2d4"
            if (boardGrid[7][6] == 'N' && boardGrid[5][5] == '.') return "g1f3"
        } else {
            if (boardGrid[1][4] == 'p' && boardGrid[3][4] == '.') return "e7e5"
            if (boardGrid[1][2] == 'p' && boardGrid[3][2] == '.') return "c7c5"
            if (boardGrid[0][6] == 'n' && boardGrid[2][5] == '.') return "g8f6"
        }
        return if (isBlackTurn) "e7e5" else "e2e4"
    }

    override fun onDestroy() {
        isScanning = false
        mainHandler.removeCallbacks(scanRunnable)
        networkExecutor.shutdownNow()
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
        private var moveUci: String = ""

        private val squarePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#552ECC71")
            style = Paint.Style.FILL
        }

        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF2ECC71")
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }

        private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E62ECC71")
            style = Paint.Style.STROKE
            strokeWidth = 16f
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
          
