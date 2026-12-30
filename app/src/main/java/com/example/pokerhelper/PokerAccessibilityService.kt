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
    private var isPolling = false

    // Stability & round-lock state
    private var lockedRoundRankSig = ""
    private var awaitingNextRound = false
    private var lastCandidateFullSig = ""
    private var stableStreak = 0

    private val validRanks = setOf("2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K", "A")
    private val fallbackSuits = listOf('C', 'D', 'H', 'S', 'C')

    companion object {
        var isRunning = false
        var tapDelayMs = 120L
        var onLog: ((String) -> Unit)? = null

        private const val POLL_INTERVAL_MS = 100L
        private const val REQUIRED_STABLE_READS = 2 // 2 consecutive identical reads (100ms apart)
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                isPolling = false
                return
            }
            try {
                scanAndAct()
            } catch (e: Throwable) {
                onLog?.invoke("ERR: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        onLog?.invoke("Accessibility service connected.")
        startPollingIfNeeded()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (isRunning) {
            startPollingIfNeeded()
        }
    }

    private fun startPollingIfNeeded() {
        if (!isPolling) {
            isPolling = true
            handler.removeCallbacks(pollRunnable)
            handler.post(pollRunnable)
        }
    }

    private fun resetStability() {
        lastCandidateFullSig = ""
        stableStreak = 0
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String? {
        val t = node.text?.toString()?.trim()?.uppercase()
        if (!t.isNullOrEmpty()) return t
        val cd = node.contentDescription?.toString()?.trim()?.uppercase()
        if (!cd.isNullOrEmpty()) return cd
        return null
    }

    private fun scanAndAct() {
        val root = rootInActiveWindow ?: return
        val activePkg = root.packageName?.toString() ?: return
        if (activePkg == packageName) return

        val flatNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, flatNodes)

        // 1. Collect all visible rank nodes
        val rankPairs = flatNodes.mapNotNull { node ->
            val label = nodeLabel(node)
            if (label != null && label in validRanks) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) Triple(label, node, r) else null
            } else null
        }

        // 2. If fewer than 5 cards are on screen (between deals / flipping), immediately unlock for next hand
        if (rankPairs.size < 5) {
            awaitingNextRound = false
            lockedRoundRankSig = ""
            resetStability()
            return
        }

        // 3. Group the 5 playing cards on the same horizontal row
        val cardRow = rankPairs
            .groupBy { it.third.centerY() / 120 }
            .values
            .firstOrNull { it.size == 5 }
            ?.sortedBy { it.third.centerX() }
            ?: rankPairs.takeLast(5).sortedBy { it.third.centerX() }

        val rankTexts = cardRow.map { it.first }
        val rankSig = rankTexts.joinToString("-")

        // 4. Past-deal protection: if we already played this exact round, ignore until cards clear or change
        if (awaitingNextRound) {
            if (rankSig == lockedRoundRankSig) {
                return
            } else {
                // Brand new 5-card hand appeared directly without a blank frame — reset and evaluate it
                awaitingNextRound = false
                lockedRoundRankSig = ""
                resetStability()
            }
        }

        // 5. Read suits for all 5 cards right now
        val tapRects = cardRow.map { Rect(it.third) }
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
                ) ?: run {
                    resetStability()
                    return
                }
            } else {
                fallbackSuits[idx]
            }

            val dbg = ScreenCaptureService.lastDebug
            // Reject mid-flip / dark-background frames instantly and recheck in 100ms
            if (ScreenCaptureService.isCapturing &&
                (dbg == "noIcon" || dbg.contains("1.00 m=1.00 b=1.00"))
            ) {
                resetStability()
                return
            }

            debugList.add("$rankText:$dbg")

            val rankInt = when (rankText) {
                "2" -> 2; "3" -> 3; "4" -> 4; "5" -> 5; "6" -> 6
                "7" -> 7; "8" -> 8; "9" -> 9; "10" -> 10
                "J" -> 11; "Q" -> 12; "K" -> 13; "A" -> 14
                else -> {
                    resetStability()
                    return
                }
            }
            cards.add(Card(rankInt, suit))
        }

        // 6. Double-check stability: require the exact same 5 ranks AND 5 suits twice in a row (100ms apart)
        val fullSig = cards.joinToString("-") { "${it.rank}${it.suit}" }
        if (fullSig == lastCandidateFullSig) {
            stableStreak++
        } else {
            lastCandidateFullSig = fullSig
            stableStreak = 1
            return // Wait 100ms to confirm it didn't change mid-animation
        }

        if (stableStreak < REQUIRED_STABLE_READS) return

        // 7. Verified & stable! Lock this round so it cannot double-tap or leak into the next deal
        lockedRoundRankSig = rankSig
        awaitingNextRound = true
        resetStability()

        val holds = PokerEngine.getOptimalHolds(cards)
        val suitStatus = if (ScreenCaptureService.isCapturing) "FULL" else "RANK-ONLY"
        onLog?.invoke("[$suitStatus] Hand: $fullSig | Hold: $holds")
        onLog?.invoke("DBG: ${debugList.joinToString(" | ")}")

        // 8. Tap the optimal holds using the exact current card rectangles
        holds.forEachIndexed { idx, slot ->
            val r = tapRects[slot]
            val tapX = r.exactCenterX()
            val tapY = r.exactCenterY()
            handler.postDelayed({
                tapAt(tapX, tapY)
            }, (idx + 1) * tapDelayMs)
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

    override fun onInterrupt() {
        isPolling = false
        handler.removeCallbacks(pollRunnable)
    }

    override fun onDestroy() {
        isPolling = false
        handler.removeCallbacks(pollRunnable)
        super.onDestroy()
    }
}
