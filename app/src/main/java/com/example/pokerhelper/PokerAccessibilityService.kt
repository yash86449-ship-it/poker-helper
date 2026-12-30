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
            if (now - lastCheckTime < 800L) return
            lastCheckTime = now

            val flatNodes = mutableListOf<AccessibilityNodeInfo>()
            collectAllNodes(root, flatNodes)

            // 1. Find HOLD buttons using both text and contentDescription
            val holdPairs = flatNodes.filter {
                val label = nodeLabel(it)
                label == "HOLD" || label?.contains("HOLD") == true
            }.map { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                node to r
            }.filter { (_, r) -> r.width() > 0 && r.height() > 0 }
             .sortedBy { it.second.centerX() }

            if (holdPairs.size < 5) {
                onLog?.invoke("DEBUG: Found ${holdPairs.size} HOLD buttons (need 5)")
                return
            }
            val fiveHolds = holdPairs.take(5)

            // 2. Collect all valid rank nodes with their screen bounds
            val rankPairs = flatNodes.mapNotNull { node ->
                val label = nodeLabel(node)
                if (label != null && label in validRanks) {
                    val r = Rect()
                    node.getBoundsInScreen(r)
                    if (r.width() > 0 && r.height() > 0) Triple(label, node, r) else null
                } else null
            }

            if (rankPairs.size < 5) {
                onLog?.invoke("DEBUG: Found ${rankPairs.size} rank nodes (need 5)")
                return
            }

            // 3. Match each HOLD button to the closest rank above it
            val cards = mutableListOf<Card>()
            val holdRects = mutableListOf<Rect>()

            for ((idx, holdPair) in fiveHolds.withIndex()) {
                val hRect = holdPair.second
                holdRects.add(hRect)

                val matched = rankPairs
                    .filter { (_, _, rRect) -> rRect.centerY() < hRect.centerY() }
                    .minByOrNull { (_, _, rRect) ->
                        val dx = kotlin.math.abs(rRect.centerX() - hRect.centerX())
                        val dy = hRect.top - rRect.bottom
                        dx * 3 + kotlin.math.max(0, dy)
                    }

                if (matched == null) {
                    onLog?.invoke("DEBUG: No rank matched for slot $idx")
                    return
                }

                val rankText = matched.first
                val rRect = matched.third

                val suit = if (ScreenCaptureService.isCapturing) {
                    ScreenCaptureService.detectSuitBelow(rRect.left, rRect.bottom, rRect.right, rRect.height())
                        ?: fallbackSuits[idx]
                } else {
                    fallbackSuits[idx]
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
                val targetRect = holdRects[slot]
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
