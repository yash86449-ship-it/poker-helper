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
    private var lastCheckTime = 0L

    private val validRanks = setOf("2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K", "A")
    private val fallbackSuits = listOf('C', 'D', 'H', 'S', 'C')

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
        try {
            val root = rootInActiveWindow ?: return
            val activePkg = root.packageName?.toString() ?: return
            if (activePkg == packageName) return

            val now = System.currentTimeMillis()
            if (now - lastCheckTime < 800L) return
            lastCheckTime = now

            val flatNodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(root, flatNodes)

            val rankNodes = flatNodes.filter {
                val t = it.text?.toString()?.trim()?.uppercase()
                t != null && t in validRanks
            }
            val holdNodes = flatNodes.filter {
                it.text?.toString()?.trim()?.uppercase() == "HOLD"
            }

            if (rankNodes.size < 5) return

            val handRankNodes = rankNodes.takeLast(5)
            val cards = mutableListOf<Card>()
            val rects = mutableListOf<Rect>()

            for (node in handRankNodes) {
                val rankText = node.text?.toString()?.trim()?.uppercase() ?: return
                val r = Rect()
                node.getBoundsInScreen(r)
                rects.add(r)

                val fallbackSuit = fallbackSuits[(rects.size - 1).coerceIn(0, 4)]
                val suit = if (ScreenCaptureService.isCapturing) {
                    ScreenCaptureService.detectSuitBelow(r.left, r.bottom, r.right, r.height()) ?: fallbackSuit
                } else {
                    fallbackSuit
                }

                val rankInt = when (rankText) {
                    "2" -> 2; "3" -> 3; "4" -> 4; "5" -> 5; "6" -> 6
                    "7" -> 7; "8" -> 8; "9" -> 9; "10" -> 10
                    "J" -> 11; "Q" -> 12; "K" -> 13; "A" -> 14
                    else -> return
                }
                cards.add(Card(rankInt, suit))
            }

            val signature = cards.joinToString("-") { "${it.rank}${it.suit}" }
            if (signature == lastSignature) return
            lastSignature = signature

            val holds = PokerEngine.getOptimalHolds(cards)
            val suitStatus = if (ScreenCaptureService.isCapturing) "FULL" else "RANK-ONLY"
            onLog?.invoke("[$suitStatus] Hand: $signature | Hold slots: $holds")

            holds.forEachIndexed { idx, slot ->
                val targetRect = if (holdNodes.size == 5) {
                    val hr = Rect()
                    holdNodes[slot].getBoundsInScreen(hr)
                    hr
                } else {
                    rects[slot]
                }
                handler.postDelayed({
                    tapAt(targetRect.exactCenterX(), targetRect.exactCenterY())
                }, (idx + 1) * tapDelayMs)
            }
        } catch (e: Throwable) {
            onLog?.invoke("ERR: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo?, out: MutableList<AccessibilityNodeInfo>) {
        if (node == null) return
        out.add(node)
        for (i in 0 until node.childCount) {
            collectAllNodes(node.getChild(i), out)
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
