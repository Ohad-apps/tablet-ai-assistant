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
        @Volatile var lastEventAt: Long = 0
    }
    override fun onServiceConnected() { instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            lastEventAt = System.currentTimeMillis()
    }
    // Wait until the screen stops changing (no content/window events for
    // 300ms), capped at 1.2s instead of a blind fixed sleep.
    suspend fun waitForStable() {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 1200) {
            kotlinx.coroutines.delay(50)
            val now = System.currentTimeMillis()
            if (now - start >= 300 && now - lastEventAt >= 300) break
        }
    }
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
                // Filter noise: zero-size/offscreen nodes and exact duplicates
                // contribute nothing to the decision.
                val dup = out.any { it.text == text && it.desc == desc &&
                    it.bounds.centerX() == r.centerX() && it.bounds.centerY() == r.centerY() }
                if (r.width() > 0 && r.height() > 0 && !dup)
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

// --- Screen mirroring (local overwrite only, never cloud-stored) + tap marker ---
object ScreenMirror {
    @Volatile var latestJpeg: ByteArray? = null
    @Volatile var latestAt: Long = 0
}
suspend fun AssistantAccessibilityService.captureScreen(ctx: android.content.Context): ByteArray? {
    if (android.os.Build.VERSION.SDK_INT < 30) return null
    val bmp = kotlinx.coroutines.suspendCancellableCoroutine<android.graphics.Bitmap?> { cont ->
        takeScreenshot(android.view.Display.DEFAULT_DISPLAY,
            java.util.concurrent.Executors.newSingleThreadExecutor(),
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    val hb = r.hardwareBuffer
                    val b = android.graphics.Bitmap.wrapHardwareBuffer(hb, r.colorSpace)
                        ?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    hb.close(); cont.resumeWith(Result.success(b))
                }
                override fun onFailure(code: Int) { cont.resumeWith(Result.success(null)) }
            })
    } ?: return null
    val scale = minOf(1f, 1000f / maxOf(bmp.width, bmp.height))
    val scaled = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(
        bmp, (bmp.width * scale).toInt(), (bmp.height * scale).toInt(), true) else bmp
    // Set-of-Mark: numbered boxes around accessibility elements, numbers
    // match the tree indices the model clicks by.
    val marked = scaled.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
    val canvas = android.graphics.Canvas(marked)
    val boxPaint = android.graphics.Paint().apply {
        color = 0xFF8FB79C.toInt(); style = android.graphics.Paint.Style.STROKE; strokeWidth = 3f }
    val bgPaint = android.graphics.Paint().apply { color = 0xFF8FB79C.toInt() }
    val textPaint = android.graphics.Paint().apply {
        color = android.graphics.Color.BLACK; textSize = 26f; isFakeBoldText = true }
    for (n in AssistantAccessibilityService.lastNodes) {
        if (!n.clickable && !n.editable && n.text.isBlank() && n.desc.isBlank()) continue
        val l = n.bounds.left * scale; val t = n.bounds.top * scale
        val r = n.bounds.right * scale; val b = n.bounds.bottom * scale
        if (r - l < 4 || b - t < 4) continue
        canvas.drawRect(l, t, r, b, boxPaint)
        val label = n.index.toString()
        canvas.drawRect(l, maxOf(0f, t - 30f), l + textPaint.measureText(label) + 10f, t, bgPaint)
        canvas.drawText(label, l + 5f, maxOf(24f, t - 6f), textPaint)
    }
    val out = java.io.ByteArrayOutputStream()
    marked.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, out)
    val bytes = out.toByteArray()
    // Overwrite the single local copy every capture; no cloud storage.
    runCatching { java.io.File(ctx.filesDir, "last_screen.jpg").writeBytes(bytes) }
    ScreenMirror.latestJpeg = bytes; ScreenMirror.latestAt = System.currentTimeMillis()
    return bytes
}

object TapMarker {
    fun show(ctx: android.content.Context, x: Float, y: Float) {
        if (!android.provider.Settings.canDrawOverlays(ctx)) return
        val wm = ctx.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
        val d = ctx.resources.displayMetrics.density
        val size = (56 * d).toInt()
        val ring = android.view.View(ctx).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0x336E9B7E); setStroke((3 * d).toInt(), 0xFF9DBEA8.toInt())
            }
        }
        val p = android.view.WindowManager.LayoutParams(size, size,
            android.view.WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            android.graphics.PixelFormat.TRANSLUCENT).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.LEFT
            this.x = (x - size / 2).toInt(); this.y = (y - size / 2).toInt()
        }
        runCatching { wm.addView(ring, p) }
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            runCatching { wm.removeView(ring) }
        }, 1100)
    }
}
