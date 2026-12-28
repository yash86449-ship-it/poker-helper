package com.example.pokerhelper

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnToggle: Button
    private lateinit var cardButtons: List<Button>

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
            PokerAccessibilityService.isRunning = true
            btnToggle.text = "Stop Service"
            tvStatus.text = "Service Status: ON (Full Suit Capture)"
            tvStatus.setTextColor(Color.parseColor("#4CAF50"))
            tvLog.text = "Screen capture started.\n${tvLog.text}"
        } else {
            tvLog.text = "Screen capture permission denied.\n${tvLog.text}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvServiceStatus)
        tvLog = findViewById(R.id.tvLog)
        btnToggle = findViewById(R.id.btnToggleService)
        val btnSettings = findViewById<Button>(R.id.btnOpenSettings)
        val btnDeal = findViewById<Button>(R.id.btnDealMock)
        val tvDelay = findViewById<TextView>(R.id.tvDelayLabel)
        val seekDelay = findViewById<SeekBar>(R.id.seekDelay)

        cardButtons = listOf(
            findViewById(R.id.card0),
            findViewById(R.id.card1),
            findViewById(R.id.card2),
            findViewById(R.id.card3),
            findViewById(R.id.card4)
        )

        PokerAccessibilityService.onLog = { msg ->
            runOnUiThread {
                tvLog.text = "$msg\n${tvLog.text}"
            }
        }

        btnSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnToggle.setOnClickListener {
            if (!PokerAccessibilityService.isRunning) {
                val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                captureLauncher.launch(mpManager.createScreenCaptureIntent())
            } else {
                PokerAccessibilityService.isRunning = false
                stopService(Intent(this, ScreenCaptureService::class.java))
                btnToggle.text = "Start Service"
                tvStatus.text = "Service Status: OFF"
                tvStatus.setTextColor(Color.parseColor("#FF9800"))
            }
        }

        seekDelay.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                PokerAccessibilityService.tapDelayMs = progress.toLong()
                tvDelay.text = "Tap Delay: $progress ms"
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        btnDeal.setOnClickListener {
            tvLog.text = "Switch to Chrome to test Stake auto-hold.\n${tvLog.text}"
        }
    }
}
