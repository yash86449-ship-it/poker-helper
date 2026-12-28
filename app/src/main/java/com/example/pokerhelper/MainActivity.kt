package com.example.pokerhelper

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnToggle: Button
    private lateinit var cardButtons: List<Button>

    private val deck = listOf(
        "AS", "KS", "QS", "JS", "10S", "9S", "8S", "7S", "6S", "5S", "4S", "3S", "2S",
        "AH", "KH", "QH", "JH", "10H", "9H", "8H", "7H", "6H", "5H", "4H", "3H", "2H",
        "AD", "KD", "QD", "JD", "10D", "9D", "8D", "7D", "6D", "5D", "4D", "3D", "2D",
        "AC", "KC", "QC", "JC", "10C", "9C", "8C", "7C", "6C", "5C", "4C", "3C", "2C"
    )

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

        cardButtons.forEach { btn ->
            btn.setOnClickListener {
                btn.setBackgroundColor(Color.parseColor("#2E7D32"))
            }
        }

        PokerAccessibilityService.onLog = { msg ->
            runOnUiThread {
                tvLog.text = "$msg\n${tvLog.text}"
            }
        }

        btnSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        btnToggle.setOnClickListener {
            PokerAccessibilityService.isRunning = !PokerAccessibilityService.isRunning
            if (PokerAccessibilityService.isRunning) {
                btnToggle.text = "Stop Service"
                tvStatus.text = "Service Status: ON"
                tvStatus.setTextColor(Color.parseColor("#4CAF50"))
            } else {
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
            val hand = deck.shuffled().take(5)
            cardButtons.forEachIndexed { idx, btn ->
                val cardStr = hand[idx]
                btn.text = cardStr
                btn.setBackgroundColor(Color.parseColor("#222222"))
                if (cardStr.endsWith("H") || cardStr.endsWith("D")) {
                    btn.setTextColor(Color.parseColor("#FF6666"))
                } else {
                    btn.setTextColor(Color.WHITE)
                }
            }
        }
    }
}
