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
    private var lastRankSignature = ""
    private var pendingRankSignature = ""
    private var pendingRunnable: Runnable? = null
    private var awaitingNextRound = false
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

    private fun nodeLabel(node: AccessibilityNodeInfo): String? {
        val t = node.text?.toString()?.trim()?.uppercase()
        if (!t.isNullOrEmpty()) return t
        val cd = node.contentDescription?.toString()?.trim()?.uppercase()
        if (!cd.isNullOrEmpty()) return cd
        return null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isRunning || event == null) return
        try {
            val root = rootInActiveWindow ?: return
            val activePkg = root.packageName?.toString() ?: return
            if (activePkg == packageName) return

            val now = System.currentTimeMillis()
            if (now - lastCheckTime < 500L) return
            lastCheckTime = now

            val flatNodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(root, flatNodes)

            // 1. Collect all valid rank nodes with screen bounds
            val rankPairs = flatNodes.mapNotNull { node ->
                val label = nodeLabel(node)
                if (label != null && label in validRanks) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) Triple(label, node, r) else null
                } else null
            }

            // If fewer than 5 cards are visible (between rounds / cards flipped), unlock for the next round
            if (rankPairs.size < 5) {
                if (awaitingNextRound) {
                    awaitingNextRound = false
                    lastRankSignature = ""
                    pendingRankSignature = ""
                    pendingRunnable?.let { handler.removeCallbacks(it) }
                }
                return
            }

            // Already played this round — ignore the updated/draw cards until the next round starts
            if (awaitingNextRound) return

            // 2. Group ranks that sit on the same horizontal row (the 5 playing cards)
            val cardRow = rankPairs
                .groupBy { it.third.centerY() / 120 }
                .values
                .firstOrNull { it.size == 5 }
                ?.sortedBy { it.third.centerX() }
                ?: rankPairs.takeLast(5).sortedBy { it.third.centerX() }

            val rankTexts = cardRow.map { it.first }
            val rankSig = rankTexts.joinToString("-")

            if (rankSig == lastRankSignature || rankSig == pendingRankSignature) return

            // Wait 1.2s for Stake's card flip animation to finish before reading colors
            pendingRankSignature = rankSig
            pendingRunnable?.let { handler.removeCallbacks(it) }

            val tapRects = cardRow.map { Rect(it.third) }
            val runnable = Runnable {
                processSettledHand(rankSig, rankTexts, tapRects)
            }
            pendingRunnable = runnable
            handler.postDelayed(runnable, 1800L)

        } catch (e: Throwable) {
            onLog?.invoke("ERR: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun processSettledHand(
        rankSig: String,
        rankTexts: List<String>,
        tapRects: List<Rect>
    ) {
        try {
            val cards = mutableListOf<Card>()
            val debugList = mutableListOf<String>()
            for ((idx, rankText) in rankTexts.withIndex()) {
                val rRect = tapRects[idx]
                val suit = if (ScreenCaptureService.isCapturing) {
                    ScreenCaptureService.detectSuitFromRankBox(
                        rRect.left,
                        rRect.top,
                        rRect.right,
                        rRect.bottom
                    ) ?: fallbackSuits[idx]
                } else {
                    fallbackSuits[idx]
                }
                debugList.add("$rankText:${ScreenCaptureService.lastDebug}")

                val rankInt = when (rankText) {
                    "2" -> 2; "3" -> 3; "4" -> 4; "5" -> 5; "6" -> 6
                    "7" -> 7; "8" -> 8; "9" -> 9; "10" -> 10
                    "J" -> 11; "Q" -> 12; "K" -> 13; "A" -> 14
                    else -> return
                }
                cards.add(Card(rankInt, suit))
            }

            // Lock until next round so draw/replacement cards are ignored
            lastRankSignature = rankSig
            pendingRankSignature = ""
            awaitingNextRound = true

            val signature = cards.joinToString("-") { "${it.rank}${it.suit}" }
            val holds = PokerEngine.getOptimalHolds(cards)
            val suitStatus = if (ScreenCaptureService.isCapturing) "FULL" else "RANK-ONLY"
            onLog?.invoke("[$suitStatus] Hand: $signature | Hold: $holds")
            onLog?.invoke("DBG: ${debugList.joinToString(" | ")}")

            holds.forEachIndexed { idx, slot ->
                val r = tapRects[slot]
                val tapX = r.exactCenterX()
                val tapY = r.exactCenterY()
                handler.postDelayed({
                    tapAt(tapX, tapY)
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
