package com.example.chesslivescanner

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val screenCaptureLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                val serviceIntent = Intent(this, ScreenScannerService::class.java).apply {
                    putExtra(ScreenScannerService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(ScreenScannerService.EXTRA_RESULT_DATA, result.data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(serviceIntent)
                } else {
                    startService(serviceIntent)
                }
                statusText.text = "Scanner Running! Overlay & Capture Active."
            } else {
                statusText.text = "Screen capture permission denied."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 96, 48, 48)
        }

        val titleText = TextView(this).apply {
            text = "Chess Assistant (Live Scanner)"
            textSize = 22f
        }

        statusText = TextView(this).apply {
            text = "Grant Overlay permission, then start Live Scanner."
            textSize = 15f
            setPadding(0, 24, 0, 36)
        }

        val overlayBtn = Button(this).apply {
            text = "1. Grant Overlay Permission"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                } else {
                    statusText.text = "Overlay permission already granted."
                }
            }
        }

        val startBtn = Button(this).apply {
            text = "2. Start Screen Scanner"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    statusText.text = "Please grant Overlay permission first!"
                    return@setOnClickListener
                }
                val projectionManager =
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                screenCaptureLauncher.launch(projectionManager.createScreenCaptureIntent())
            }
        }

        val stopBtn = Button(this).apply {
            text = "3. Stop Scanner"
            setOnClickListener {
                stopService(Intent(this@MainActivity, ScreenScannerService::class.java))
                statusText.text = "Scanner stopped."
            }
        }

        root.addView(titleText)
        root.addView(statusText)
        root.addView(overlayBtn)
        root.addView(startBtn)
        root.addView(stopBtn)
        setContentView(root)
    }
}
