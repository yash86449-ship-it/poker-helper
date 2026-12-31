package com.example.pokerhelper

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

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

    // Floating ON/OFF + Live Card/Lock + Suit Debug overlay state
    private var windowManager: WindowManager? = null
    private var floatingContainer: LinearLayout? = null
    private var togglePill: TextView? = null
    private var cardsInfoPill: TextView? = null
    private var debugPill: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    private val validRanks = setOf("2", "3", "4", "5", "6", "7", "8", "9", "10", "J", "Q", "K", "A")
    private val fallbackSuits = listOf('C', 'D', 'H', 'S', 'C')

    companion object {
        var isRunning = false
        var tapDelayMs = 180L                            // Slightly safer gap so Chrome never drops a tap
        var onLog: ((String) -> Unit)? = null

        private const val POLL_INTERVAL_MS = 100L
        private const val REQUIRED_STABLE_READS = 2      // 2 identical reads 100ms apart
        private const val AFTER_HOLDS_TO_DEAL_MS = 520L  // Extra settle time before hitting DEAL
        private const val BET_AGAIN_TIMEOUT_MS = 5000L   // Safety reset if BET AGAIN isn't found
        private const val BUSY_WATCHDOG_MS = 3800L       // Hard safety unlock if a callback ever drops
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                isPolling = false
                return
            }
            try {
                tick()
            } catch (_: Throwable) {
                // Keep polling quietly without cluttering log
            } finally {
                handler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        showFloatingOverlay()
        startPollingIfNeeded()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (isRunning) startPollingIfNeeded()
    }

    private fun showFloatingOverlay() {
        if (floatingContainer != null) {
            updateFloatingToggleStyle()
            return
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            elevation = 12f
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Left: ON / OFF Toggle Pill
        val toggleTv = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(28, 16, 28, 16)
        }

        // Right: Live Cards + Locked Hold Display Pill
        val infoTv = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(24, 16, 28, 16)
            text = "Waiting..."
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 40f
                setColor(Color.parseColor("#E61E293B"))
                setStroke(2, Color.parseColor("#80FFFFFF"))
            }
        }

        val infoLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = 12
        }

        topRow.addView(toggleTv)
        topRow.addView(infoTv, infoLp)

        // Bottom: Suit Detection Debug Pill (shows exact R/B count & t/m/b ratios)
        val dbgTv = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.START
            setPadding(20, 10, 20, 10)
            text = "Suit debug ready..."
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24f
                setColor(Color.parseColor("#CC0F172A"))
                setStroke(1, Color.parseColor("#66FFFFFF"))
            }
        }

        val dbgLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = 8
        }

        container.addView(topRow)
        container.addView(dbgTv, dbgLp)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 24
            y = 180
        }

        // Smooth drag anywhere on the bar + tap ON/OFF to toggle
        var initialX = 0
        var initialY = 0
        var touchX = 0f
        var touchY = 0f
        var isDragging = false

        val dragListener = View.OnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) {
                        isDragging = true
                        params.x = initialX + dx
                        params.y = initialY + dy
                        wm.updateViewLayout(container, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging && view == toggleTv) {
                        toggleRunning()
                    }
                    true
                }
                else -> false
            }
        }

        toggleTv.setOnTouchListener(dragListener)
        infoTv.setOnTouchListener(dragListener)
        dbgTv.setOnTouchListener(dragListener)

        floatingContainer = container
        togglePill = toggleTv
        cardsInfoPill = infoTv
        debugPill = dbgTv
        overlayParams = params
        updateFloatingToggleStyle()

        try {
            wm.addView(container, params)
        } catch (_: Throwable) {
            floatingContainer = null
        }
    }

    private fun updateCardsOverlay(text: String) {
        handler.post {
            cardsInfoPill?.text = text
        }
    }

    private fun formatCardsShort(cards: List<Card>): String {
        return cards.joinToString(" ") { c ->
            val r = when (c.rank) {
                11 -> "J"; 12 -> "Q"; 13 -> "K"; 14 -> "A"; else -> c.rank.toString()
            }
            val s = when (c.suit) {
                'H' -> "♥"; 'D' -> "♦"; 'S' -> "♠"; 'C' -> "♣"; else -> c.suit.toString()
            }
            "$r$s"
        }
    }

    private fun toggleRunning() {
        isRunning = !isRunning
        if (isRunning) {
            enterPhase(Phase.WAIT_FOR_CARDS)
            lockedRoundRankSig = ""
            badFrameStreak = 0
            resetStability()
            updateCardsOverlay("Ready")
            startPollingIfNeeded()
        } else {
            isPolling = false
            handler.removeCallbacksAndMessages(null)
            enterPhase(Phase.WAIT_FOR_CARDS)
            resetStability()
            updateCardsOverlay("Paused")
        }
        updateFloatingToggleStyle()
    }

    private fun updateFloatingToggleStyle() {
        val tv = togglePill ?: return
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 40f
            setColor(if (isRunning) Color.parseColor("#E616A34A") else Color.parseColor("#E6DC2626"))
            setStroke(2, Color.parseColor("#99FFFFFF"))
        }
        tv.background = bg
        tv.text = if (isRunning) "● ON" else "● OFF"
    }

    private fun removeFloatingOverlay() {
        val view: View? = floatingContainer
        if (view != null) {
            try {
                windowManager?.removeView(view)
            } catch (_: Throwable) {
            }
            floatingContainer = null
            togglePill = null
            cardsInfoPill = null
            debugPill = null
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
        // Keep floating pill synced if toggled from MainActivity
        togglePill?.let {
            val expected = if (isRunning) "● ON" else "● OFF"
            if (it.text.toString() != expected) updateFloatingToggleStyle()
        }

        val root = rootInActiveWindow ?: return
        val activePkg = root.packageName?.toString() ?: return
        if (activePkg == packageName) return

        // Watchdog: never let BUSY_ACTING freeze the app
        if (phase == Phase.BUSY_ACTING) {
            if (System.currentTimeMillis() - busySinceMs > BUSY_WATCHDOG_MS) {
                enterPhase(Phase.WAIT_FOR_CARDS)
                lockedRoundRankSig = ""
                badFrameStreak = 0
                resetStability()
            }
            return
        }

        val flatNodes = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, flatNodes)

        // PHASE: WAIT_FOR_BET_AGAIN
        if (phase == Phase.WAIT_FOR_BET_AGAIN) {
            val elapsed = System.currentTimeMillis() - betAgainWaitStartedAt
            val betAgainRect = findButtonRect(flatNodes, "BET AGAIN")

            if (betAgainRect != null) {
                tapAt(betAgainRect.exactCenterX(), betAgainRect.exactCenterY())
                enterPhase(Phase.BUSY_ACTING)
                handler.postDelayed({
                    enterPhase(Phase.WAIT_FOR_CARDS)
                    lockedRoundRankSig = ""
                    badFrameStreak = 0
                    resetStability()
                }, 400L)
            } else if (elapsed > BET_AGAIN_TIMEOUT_MS) {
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

            ScreenCaptureService.lastDebugPerCard[idx] =
                "${rankText}${suit}: ${ScreenCaptureService.lastDebug}"

            val dbg = ScreenCaptureService.lastDebug
            if (ScreenCaptureService.isCapturing &&
                (dbg.contains("noIcon") || dbg.contains("1.00 m=1.00 b=1.00"))
            ) {
                badFrameStreak++
                if (badFrameStreak < 6) {
                    resetStability()
                    return
                }
            }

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
        val shortCards = formatCardsShort(cards)
        val holdLabel = if (holds.isEmpty()) "NONE" else holds.joinToString(",")

        // Update floating overlay right next to ON/OFF pill
        updateCardsOverlay("$shortCards | 🔒[$holdLabel]")

        // Update bottom suit debug pill with all 5 cards' R/B counts & t/m/b ratios
        val debugLines = ScreenCaptureService.lastDebugPerCard.joinToString("\n")
        handler.post { debugPill?.text = debugLines }

        // Clean log: ONLY cards and chosen hold values
        onLog?.invoke("Hand: $fullSig | Hold: $holds")

        // 1. Tap each held card (center of card body for better hit accuracy)
        holds.forEachIndexed { idx, slot ->
            val r = tapRects[slot]
            val tapX = r.exactCenterX()
            val tapY = r.exactCenterY() + (r.height() * 0.15f)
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
                tapAt(freshDealRect.exactCenterX(), freshDealRect.exactCenterY())
                betAgainWaitStartedAt = System.currentTimeMillis()
                enterPhase(Phase.WAIT_FOR_BET_AGAIN)
            } else {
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
        removeFloatingOverlay()
        super.onDestroy()
    }
}
