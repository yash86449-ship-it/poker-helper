package com.example.pokerhelper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class PokerAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastSignature = ""

    companion object {
        var isRunning = false
        var tapDelayMs = 150L
        var onLog: ((String) -> Unit)? = null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        onLog?.invoke("Accessibility service connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isRunning || event == null) return
        val root = rootInActiveWindow ?: return

        val cardNodes = mutableListOf<Pair<Card, AccessibilityNodeInfo>>()
        for (i in 0..4) {
            val found = root.findAccessibilityNodeInfosByViewId("$packageName:id/card$i")
            val node = found?.firstOrNull() ?: return
            val text = node.text?.toString() ?: return
            val card = Card.parse(text) ?: return
            cardNodes.add(card to node)
        }

        val signature = cardNodes.joinToString("-") { "${it.first.rank}${it.first.suit}" }
        if (signature == lastSignature) return
        lastSignature = signature

        val holds = PokerEngine.getOptimalHolds(cardNodes.map { it.first })
        onLog?.invoke("Hand: $signature | Holding slots: $holds")

        holds.forEachIndexed { idx, slot ->
            val node = cardNodes[slot].second
            val rect = Rect()
            node.getBoundsInScreen(rect)
            handler.postDelayed({
                tapAt(rect.exactCenterX(), rect.exactCenterY())
            }, (idx + 1) * tapDelayMs)
        }
    }

    private fun tapAt(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        dispatchGesture(gesture, null, null)
    }

    override fun onInterrupt() {}
}
