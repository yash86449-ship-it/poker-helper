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

    private enum class Phase {
        WAIT_FOR_CARDS,
        BUSY_ACTING,
        WAIT_FOR_BET_AGAIN
    }

    private val handler = Handler(Looper.getMainLooper())
    private var isPolling = false
    private var phase = Phase.WAIT_FOR_CARDS

    // Stability, round-lock & watchdog state
    private var lastCandidateFullSig = ""
    private var stableStreak = 0
    private var badFrameStreak = 0
    private var lockedRoundRankSig = ""
    private var betAgainWaitStartedAt = 0L
    private var busySinceMs = 0L

    private val validRanks = setOf("2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K", "A")
    private val fallbackSuits = listOf('C', 'D', 'H', 'S', 'C')

    companion object {
        var isRunning = false
        var tapDelayMs = 130L
        var onLog: ((String) -> Unit)? = null

        private const val POLL_INTERVAL_MS = 100L
        private const val REQUIRED_STABLE_READS = 2      // 2 identical reads 100ms apart
        private const val AFTER_HOLDS_TO_DEAL_MS = 380L  // settle after last hold tap before Deal
        private const val BET_AGAIN_TIMEOUT_MS = 5000L   // safety reset if BET AGAIN isn't found
        private const val BUSY_WATCHDOG_MS = 3500L       // hard safety unlock if a callback ever drops
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                isPolling = false
                return
            }
            try {
                tick()
            } catch (e: Throwable) {
                onLog?.invoke("ERR: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        onLog?.invoke("Accessibility service connected (BET AGAIN Mode).")
        startPollingIfNeeded()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (isRunning) startPollingIfNeeded()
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

    private fun enterPhase(newPhase: Phase) {
        phase = newPhase
        if (newPhase == Phase.BUSY_ACTING) {
            busySinceMs = System.currentTimeMillis()
        }
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String? {
        val t = node.text?.toString()?.trim()?.uppercase()
        if (!t.isNullOrEmpty()) return t
        val cd = node.contentDescription?.toString()?.trim()?.uppercase()
        if (!cd.isNullOrEmpty()) return cd
        return null
    }

    private fun findButtonRect(flatNodes: List<AccessibilityNodeInfo>, exactLabel: String): Rect? {
        val target = exactLabel.uppercase()
        for (node in flatNodes) {
            val label = nodeLabel(node) ?: continue
            if (label == target) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 20 && r.height() > 20) return r
            }
        }
        return null
    }

    private fun tick() {
        val root = rootInActiveWindow ?: return
        val activePkg = root.packageName?.toString() ?: return
        if (activePkg == packageName) return

        // Watchdog: never let BUSY_ACTING freeze the app
        if (phase == Phase.BUSY_ACTING) {
            if (System.currentTimeMillis() - busySinceMs > BUSY_WATCHDOG_MS) {
                onLog?.invoke("[AUTO] Watchdog reset")
                enterPhase(Phase.WAIT_FOR_CARDS)
                lockedRoundRankSig = ""
                badFrameStreak = 0
                resetStability()
            }
            return
        }

        val flatNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, flatNodes)

        // PHASE: WAIT_FOR_BET_AGAIN (no 1.2s blind wait — taps instantly when "BET AGAIN" appears)
        if (phase == Phase.WAIT_FOR_BET_AGAIN) {
            val elapsed = System.currentTimeMillis() - betAgainWaitStartedAt
            val betAgainRect = findButtonRect(flatNodes, "BET AGAIN")

            if (betAgainRect != null) {
                onLog?.invoke("[AUTO] Tapping BET AGAIN -> next round")
                tapAt(betAgainRect.exactCenterX(), betAgainRect.exactCenterY())
                enterPhase(Phase.BUSY_ACTING)
                handler.postDelayed({
                    enterPhase(Phase.WAIT_FOR_CARDS)
                    lockedRoundRankSig = ""
                    badFrameStreak = 0
                    resetStability()
                }, 400L)
            } else if (elapsed > BET_AGAIN_TIMEOUT_MS) {
                onLog?.invoke("[AUTO] BET AGAIN timeout, resetting")
                enterPhase(Phase.WAIT_FOR_CARDS)
                lockedRoundRankSig = ""
                badFrameStreak = 0
                resetStability()
            }
            return
        }

        // PHASE: WAIT_FOR_CARDS
        val rankPairs = flatNodes.mapNotNull { node ->
            val label = nodeLabel(node)
            if (label != null && label in validRanks) {
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) Triple(label, node, r) else null
            } else null
        }

        if (rankPairs.size < 5) {
            lockedRoundRankSig = ""
            badFrameStreak = 0
            resetStability()
            return
        }

        val cardRow = rankPairs
            .groupBy { it.third.centerY() / 120 }
            .values
            .firstOrNull { it.size == 5 }
            ?.sortedBy { it.third.centerX() }
            ?: rankPairs.takeLast(5).sortedBy { it.third.centerX() }

        val rankTexts = cardRow.map { it.first }
        val rankSig = rankTexts.joinToString("-")

        // Ignore already-played round until screen transitions
        if (rankSig == lockedRoundRankSig) return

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
                    badFrameStreak++
                    if (badFrameStreak < 6) {
                        resetStability()
                        return
                    }
                    fallbackSuits[idx]
                }
            } else {
                fallbackSuits[idx]
            }

            val dbg = ScreenCaptureService.lastDebug
            if (ScreenCaptureService.isCapturing &&
                (dbg == "noIcon" || dbg.contains("1.00 m=1.00 b=1.00"))
            ) {
                badFrameStreak++
                if (badFrameStreak < 6) {
                    resetStability()
                    return
                }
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

        badFrameStreak = 0

        // Double-check stability: exact same 5 ranks & suits twice in a row (100ms apart)
        val fullSig = cards.joinToString("-") { "${it.rank}${it.suit}" }
        if (fullSig == lastCandidateFullSig) {
            stableStreak++
        } else {
            lastCandidateFullSig = fullSig
            stableStreak = 1
            return
        }
        if (stableStreak < REQUIRED_STABLE_READS) return

        // Lock this round and execute: Hold cards -> Deal -> Wait for BET AGAIN
        val dealRect = findButtonRect(flatNodes, "DEAL")
        lockedRoundRankSig = rankSig
        resetStability()
        enterPhase(Phase.BUSY_ACTING)

        val holds = PokerEngine.getOptimalHolds(cards)
        val suitStatus = if (ScreenCaptureService.isCapturing) "FULL" else "RANK-ONLY"
        onLog?.invoke("[$suitStatus] Hand: $fullSig | Hold: $holds")
        onLog?.invoke("DBG: ${debugList.joinToString(" | ")}")

        // 1. Tap each held card
        holds.forEachIndexed { idx, slot ->
            val r = tapRects[slot]
            val tapX = r.exactCenterX()
            val tapY = r.exactCenterY()
            handler.postDelayed({
                tapAt(tapX, tapY)
            }, (idx + 1) * tapDelayMs)
        }

        // 2. Tap Deal dynamically scaled to number of held cards
        val dealDelay = (holds.size + 1) * tapDelayMs + AFTER_HOLDS_TO_DEAL_MS
        handler.postDelayed({
            val freshDealRect = dealRect ?: run {
                val curRoot = rootInActiveWindow
                if (curRoot != null) {
                    val nodes = mutableListOf<AccessibilityNodeInfo>()
                    collectAllNodes(curRoot, nodes)
                    findButtonRect(nodes, "DEAL")
                } else null
            }

            if (freshDealRect != null) {
                onLog?.invoke("[AUTO] Tapping DEAL")
                tapAt(freshDealRect.exactCenterX(), freshDealRect.exactCenterY())
                betAgainWaitStartedAt = System.currentTimeMillis()
                enterPhase(Phase.WAIT_FOR_BET_AGAIN)
            } else {
                onLog?.invoke("[AUTO] DEAL button not found, resetting")
                enterPhase(Phase.WAIT_FOR_CARDS)
            }
        }, dealDelay)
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
