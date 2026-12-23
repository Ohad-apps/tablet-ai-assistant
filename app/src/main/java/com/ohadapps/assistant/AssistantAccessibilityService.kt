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

// Stage 4 actions (appended as extensions on the service via companion helpers)
fun AssistantAccessibilityService.clickIndex(index: Int): String {
    val node = AssistantAccessibilityService.lastNodes.getOrNull(index)
        ?: return "אין אלמנט $index. קרא מסך קודם."
    return tapAt(node.bounds.centerX().toFloat(), node.bounds.centerY().toFloat(), "לחיצה על [${node.index}] ${node.text.ifBlank { node.desc }}")
}

fun AssistantAccessibilityService.tapAt(x: Float, y: Float, label: String): String {
    val path = android.graphics.Path().apply { moveTo(x, y) }
    val gesture = android.accessibilityservice.GestureDescription.Builder()
        .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 80)).build()
    return if (dispatchGesture(gesture, null, null)) "בוצע: $label" else "המחווה נכשלה: $label"
}

fun AssistantAccessibilityService.swipe(up: Boolean): String {
    val dm = resources.displayMetrics
    val x = dm.widthPixels / 2f
    val y1 = dm.heightPixels * if (up) 0.75f else 0.25f
    val y2 = dm.heightPixels * if (up) 0.25f else 0.75f
    val path = android.graphics.Path().apply { moveTo(x, y1); lineTo(x, y2) }
    val gesture = android.accessibilityservice.GestureDescription.Builder()
        .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 300)).build()
    return if (dispatchGesture(gesture, null, null)) "גלילה בוצעה" else "גלילה נכשלה"
}

fun AssistantAccessibilityService.typeIntoFocused(text: String): String {
    val root = rootInActiveWindow ?: return "אין חלון פעיל"
    val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        ?: return "אין שדה ממוקד. לחץ קודם על שדה טקסט."
    val args = android.os.Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
    }
    return if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "הוקלד: $text" else "הקלדה נכשלה"
}

fun AssistantAccessibilityService.currentPackage(): String =
    rootInActiveWindow?.packageName?.toString() ?: ""
