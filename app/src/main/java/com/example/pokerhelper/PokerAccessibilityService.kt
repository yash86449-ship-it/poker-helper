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
    private var lastDumpTime = 0L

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

        // Skip logging inside our own helper app so the log stays clean
        val activePkg = root.packageName?.toString() ?: ""
        if (activePkg == packageName) return

        // Throttle dumps to once every 2 seconds
        val now = System.currentTimeMillis()
        if (now - lastDumpTime < 2000L) return
        lastDumpTime = now

        val foundTexts = mutableListOf<String>()
        collectNodes(root, foundTexts)

        if (foundTexts.isNotEmpty()) {
            val preview = foundTexts.take(40).joinToString(" | ")
            onLog?.invoke("[$activePkg]: $preview")
        } else {
            onLog?.invoke("[$activePkg]: No readable text nodes found.")
        }
    }

    private fun collectNodes(node: AccessibilityNodeInfo?, out: MutableList<String>) {
        if (node == null) return
        val t = node.text?.toString()?.trim()
        val d = node.contentDescription?.toString()?.trim()
        if (!t.isNullOrEmpty()) out.add(t)
        if (!d.isNullOrEmpty() && d != t) out.add("desc:$d")
        for (i in 0 until node.childCount) {
            collectNodes(node.getChild(i), out)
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
