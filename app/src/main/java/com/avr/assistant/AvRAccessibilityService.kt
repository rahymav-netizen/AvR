package com.avr.assistant

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class AvRAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var pendingAutoClickAction: String? = null
        @Volatile
        var pendingActionTimestamp: Long = 0L

        fun scheduleAction(action: String) {
            pendingAutoClickAction = action
            pendingActionTimestamp = System.currentTimeMillis()
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val action = pendingAutoClickAction ?: return
        if (System.currentTimeMillis() - pendingActionTimestamp > 12000L) {
            pendingAutoClickAction = null
            return
        }

        val root = rootInActiveWindow ?: return
        val pkg = event?.packageName?.toString() ?: ""
        if (!pkg.contains("whatsapp", ignoreCase = true)) return

        if (action == "SEND_WHATSAPP") {
            val sendNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/send")
            val targetNode = sendNodes.firstOrNull()
                ?: findNodeByDesc(root, listOf("gönder", "send"))
            if (targetNode != null && targetNode.isClickable) {
                targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                pendingAutoClickAction = null
            }
        } else if (action == "CALL_WHATSAPP") {
            val callNodes = root.findAccessibilityNodeInfosByViewId("com.whatsapp:id/menuitem_call")
            val targetNode = callNodes.firstOrNull()
                ?: findNodeByDesc(root, listOf("sesli arama", "voice call", "ara"))
            if (targetNode != null && targetNode.isClickable) {
                targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                pendingAutoClickAction = null
            }
        }
    }

    private fun findNodeByDesc(node: AccessibilityNodeInfo?, keywords: List<String>): AccessibilityNodeInfo? {
        if (node == null) return null
        val desc = node.contentDescription?.toString()?.lowercase() ?: ""
        if (keywords.any { desc.contains(it) }) return node
        for (i in 0 until node.childCount) {
            val found = findNodeByDesc(node.getChild(i), keywords)
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {}
}
