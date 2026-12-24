package com.ohadapps.assistant

import android.animation.ValueAnimator
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dynamic-Island style floating assistant.
 * Collapsed: small dark-green pill pinned top-center.
 * Tap: expands in place into an elongated pill with status, last reply,
 * approval row (when the agent asks), and a text input + send.
 * It never opens the full app. Long-press on the collapsed pill stops it.
 */
class OverlayService : Service() {
    private var wm: WindowManager? = null
    private var root: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var busy = false
    private var runJob: kotlinx.coroutines.Job? = null
    private lateinit var stopBtn: Button

    private lateinit var statusView: TextView
    private lateinit var planView: TextView
    private lateinit var replyScroll: ScrollView
    private lateinit var replyView: TextView
    private lateinit var input: EditText
    private lateinit var sendBtn: Button
    private lateinit var approvalRow: LinearLayout
    private lateinit var approvalText: TextView
    private lateinit var body: LinearLayout
    private lateinit var headerStatus: TextView

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val history = mutableListOf<Msg>()
    private val handler = Handler(Looper.getMainLooper())
    private var statusBase = "מוכן"
    private var dotTick = 0
    private val thinkingAnim = object : Runnable {
        override fun run() {
            if (busy) {
                dotTick = (dotTick + 1) % 4
                val dots = ".".repeat(dotTick)
                headerStatus.text = "$statusBase$dots"
                statusView.text = "$statusBase$dots"
                // leaf pulse via header alpha breathing
                headerStatus.alpha = 0.55f + 0.45f * ((dotTick % 2).toFloat())
            }
            handler.postDelayed(this, 450)
        }
    }
    private val gatePoll = object : Runnable {
        override fun run() {
            if (::planView.isInitialized) {
                val plan = PlanState.render()
                planView.text = plan
                planView.visibility = if (plan.isBlank()) View.GONE else View.VISIBLE
            }
            // Sync with tasks started elsewhere (app chat / Telegram):
            // same live status, same stop button, one task at a time.
            if (AgentRunner.busy && !busy) {
                busy = true
                sendBtn.isEnabled = false
                stopBtn.visibility = View.VISIBLE
            } else if (!AgentRunner.busy && busy && runJob?.isActive != true) {
                busy = false
                sendBtn.isEnabled = true
                stopBtn.visibility = View.GONE
                setStatus("מוכן")
            }
            if (AgentRunner.busy) setStatus(AgentRunner.status)
            val pending = Gate.pending
            if (pending != null && expanded) {
                approvalText.text = "אישור פעולה: $pending"
                approvalRow.visibility = View.VISIBLE
            } else {
                approvalRow.visibility = View.GONE
            }
            handler.postDelayed(this, 400)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun pillBg(color: Int, radiusDp: Int) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
        setStroke(dp(1), 0xFF6E9B7E.toInt())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (root != null) return START_STICKY
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        val dark = 0xF22E4036.toInt()          // deep green, near-black like Dynamic Island
        val accent = 0xFF9DBEA8.toInt()
        val lightText = 0xFFF7FAF7.toInt()

        // Header (always visible): leaf + name + live status
        headerStatus = TextView(this).apply {
            text = "מוכן"; textSize = 13f; setTextColor(0xFFF2F7F3.toInt())
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(10), dp(18), dp(10))
            addView(TextView(this@OverlayService).apply {
                text = "🌿"; textSize = 18f
            })
            addView(TextView(this@OverlayService).apply {
                text = " עוזר "; textSize = 16f; setTextColor(lightText)
                typeface = Typeface.DEFAULT_BOLD
            })
            addView(headerStatus)
        }

        // Body (expanded only): status, reply, approval, input row
        statusView = TextView(this).apply {
            text = ""; textSize = 13f; setTextColor(0xFFF2F7F3.toInt())
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), 0, dp(18), dp(4))
            visibility = View.GONE
        }
        planView = TextView(this).apply {
            text = ""; textSize = 14f; setTextColor(0xFFE4EFE6.toInt())
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(4), dp(18), dp(6))
            background = pillBg(0xFF33473B.toInt(), 22)
            visibility = View.GONE
        }
        replyView = TextView(this).apply {
            text = ""; textSize = 15f; setTextColor(lightText)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(18), dp(2), dp(18), dp(8))
        }
        replyScroll = ScrollView(this).apply {
            addView(replyView)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(120))
            visibility = View.GONE
        }
        approvalText = TextView(this).apply {
            textSize = 14f; setTextColor(lightText)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        approvalRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(14), dp(4), dp(14), dp(4))
            background = pillBg(0xFF3D5748.toInt(), 24)
            visibility = View.GONE
            addView(approvalText)
            addView(Button(this@OverlayService).apply {
                text = "אשר"; setTextColor(Color.WHITE)
                background = pillBg(0xFF6E9B7E.toInt(), 20)
                setOnClickListener { Gate.answer(true) }
            })
            addView(Button(this@OverlayService).apply {
                text = "דחה"; setTextColor(lightText)
                background = pillBg(0xFF465C4E.toInt(), 20)
                setOnClickListener { Gate.answer(false) }
            })
        }
        input = EditText(this).apply {
            hint = "כתוב לעוזר…"
            setHintTextColor(0xFFB9CFC0.toInt())
            setTextColor(lightText); textSize = 16f
            background = pillBg(0xFF33473B.toInt(), 26)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine(true)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) { send(); true } else false
            }
        }
        sendBtn = Button(this).apply {
            text = "שלח"; setTextColor(Color.WHITE); textSize = 15f
            background = pillBg(0xFF6E9B7E.toInt(), 26)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            setOnClickListener { send() }
        }
        val micBtn = Button(this).apply {
            text = "🎤"; textSize = 15f
            background = pillBg(0xFF465C4E.toInt(), 26)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { marginStart = dp(8) }
            setOnClickListener {
                when {
                    !com.ohadapps.assistant.safety.FeatureFlags.voiceIn(this@OverlayService) ->
                        setStatus("קול נכנס כבוי בהגדרות")
                    !com.ohadapps.assistant.voice.SpeechInput.hasPermission(this@OverlayService) ->
                        setStatus("אשר מיקרופון באפליקציה קודם")
                    else -> {
                        setStatus("מקשיב…")
                        com.ohadapps.assistant.voice.SpeechInput.listen(
                            this@OverlayService,
                            onResult = { text ->
                                handler.post { input.setText(text); send() }
                            },
                            onError = { err -> handler.post { setStatus(err) } })
                    }
                }
            }
        }
        val collapseBtn = Button(this).apply {
            text = "⌄"; setTextColor(lightText); textSize = 16f
            background = pillBg(0xFF465C4E.toInt(), 26)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setOnClickListener { collapse() }
        }
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(12), dp(6), dp(12), dp(14))
            addView(input)
            addView(sendBtn.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(8) }
            })
            addView(micBtn)
            addView(collapseBtn.apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = dp(8) }
            })
        }
        stopBtn = Button(this).apply {
            text = "⏹ עצור ריצה"; setTextColor(Color.WHITE); textSize = 15f
            background = pillBg(0xFFB85C5C.toInt(), 26)
            setPadding(dp(20), dp(8), dp(20), dp(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(6) }
            setOnClickListener {
                AgentRunner.stop()
                setStatus("הופסק")
            }
        }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(statusView)
            addView(planView)
            addView(stopBtn)
            addView(replyScroll)
            addView(approvalRow)
            addView(inputRow)
        }

        val island = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pillBg(dark, 30)
            elevation = dp(8).toFloat()
            addView(header)
            addView(body)
        }
        header.setOnClickListener { if (!expanded) expand() else collapse() }
        header.setOnLongClickListener { if (!expanded) { stopSelf(); true } else false }

        val p = WindowManager.LayoutParams(
            dp(190), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(14)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
        island.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_OUTSIDE && expanded && !busy) collapse()
            false
        }
        root = island
        params = p
        wm?.addView(island, p)
        handler.post(gatePoll)
        handler.post(thinkingAnim)
        return START_STICKY
    }

    private fun expandedWidth(): Int {
        val screen = resources.displayMetrics.widthPixels
        return minOf(dp(760), screen - dp(32))
    }

    private fun animateWidth(to: Int) {
        val p = params ?: return
        val from = p.width
        ValueAnimator.ofInt(from, to).apply {
            duration = 280
            addUpdateListener {
                p.width = it.animatedValue as Int
                root?.let { r -> runCatching { wm?.updateViewLayout(r, p) } }
            }
            start()
        }
    }

    private fun expand() {
        expanded = true
        body.visibility = View.VISIBLE
        val p = params ?: return
        // Focusable so the keyboard can type into the island; not touch-modal,
        // so the app underneath still receives touches outside the pill.
        p.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        p.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        root?.let { runCatching { wm?.updateViewLayout(it, p) } }
        animateWidth(expandedWidth())
        input.post {
            input.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun collapse() {
        expanded = false
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(input.windowToken, 0)
        body.visibility = View.GONE
        val p = params ?: return
        p.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        root?.let { runCatching { wm?.updateViewLayout(it, p) } }
        animateWidth(dp(190))
    }

    private fun setStatus(s: String) {
        val clean = s.lineSequence().firstOrNull { it.isNotBlank() }?.take(90) ?: ""
        statusBase = clean.removeSuffix("…")
        headerStatus.text = clean
        statusView.text = clean
        statusView.visibility = if (clean.isBlank()) View.GONE else View.VISIBLE
    }

    private fun send() {
        val text = input.text.toString().trim()
        if (text.isBlank() || busy) return
        input.setText("")
        busy = true
        sendBtn.isEnabled = false
        if (!expanded) expand()
        stopBtn.visibility = View.VISIBLE
        setStatus("חושב…")
        history.add(Msg("user", text))
        val snapshot = history.toList()
        val started = AgentRunner.start(this, snapshot,
            onStep = { step ->
                scope.launch { if (!step.contains("\n")) setStatus(step.take(90)) }
            },
            onDone = { reply, cancelled ->
                scope.launch {
                    if (!cancelled) {
                        history.add(Msg("assistant", reply))
                        replyView.text = reply
                        replyScroll.visibility = View.VISIBLE
                        replyScroll.post { replyScroll.fullScroll(View.FOCUS_DOWN) }
                    }
                    busy = false
                    sendBtn.isEnabled = true
                    stopBtn.visibility = View.GONE
                    setStatus(if (cancelled) "הופסק" else "מוכן")
                }
            }, source = "island")
        if (!started) {
            busy = false
            sendBtn.isEnabled = true
            stopBtn.visibility = View.GONE
            setStatus("עסוק במשימה קודמת")
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(gatePoll)
        handler.removeCallbacks(thinkingAnim)
        scope.cancel()
        root?.let { runCatching { wm?.removeView(it) } }
        root = null
        super.onDestroy()
    }
}
