package com.ohadapps.assistant

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

data class ScreenNode(val index: Int, val text: String, val desc: String, val cls: String,
                      val clickable: Boolean, val editable: Boolean, val bounds: Rect)

class AssistantAccessibilityService : AccessibilityService() {
    companion object {
        var instance: AssistantAccessibilityService? = null
        var lastNodes: List<ScreenNode> = emptyList()
    }
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() { if (instance == this) instance = null; super.onDestroy() }

    fun readScreen(): String {
        val root = rootInActiveWindow ?: return "אין חלון פעיל (השירות לא מחובר?)"
        val out = mutableListOf<ScreenNode>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || out.size >= 120) return
            val text = node.text?.toString()?.trim() ?: ""
            val desc = node.contentDescription?.toString()?.trim() ?: ""
            if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable) {
                val r = Rect(); node.getBoundsInScreen(r)
                out.add(ScreenNode(out.size, text, desc, node.className?.toString()?.substringAfterLast('.') ?: "",
                    node.isClickable, node.isEditable, r))
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        lastNodes = out
        if (out.isEmpty()) return "המסך ריק או לא קריא"
        return out.joinToString("\n") { n ->
            "[${n.index}] ${n.text.ifBlank { n.desc }} (${n.cls}${if (n.clickable) ", לחיץ" else ""}${if (n.editable) ", עריך" else ""}) @${n.bounds.centerX()},${n.bounds.centerY()}"
        }
    }
}
