package dev.navis.agent.service

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.*
import android.view.WindowManager.LayoutParams
import android.view.animation.DecelerateInterpolator
import androidx.activity.ComponentDialog
import androidx.activity.addCallback
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import dev.navis.agent.MainActivity
import dev.navis.agent.R
import dev.navis.agent.coordinator.TaskStatus
import dev.navis.agent.providers.FloatingStyle
import dev.navis.agent.runtime.NavisRuntime
import dev.navis.agent.ui.FloatingPanel
import dev.navis.agent.ui.NavisTheme
import dev.navis.agent.ui.VoiceCaptureActivity
import dev.navis.agent.ui.appendTranscript
import kotlin.math.abs
import kotlin.math.roundToInt

/** 使用无障碍服务自己的窗口。仅展开编辑时取得输入焦点，收起后立刻交还给前台应用。 */
internal class OverlayControlManager(
    private val service: NavisAccessibilityService,
    private val runtime: NavisRuntime
) {
    private val prefs = runtime.floating
    private val wm = requireNotNull(service.getSystemService(WindowManager::class.java))
    private val guard = service.getSystemService(KeyguardManager::class.java)
    private val slop = ViewConfiguration.get(service).scaledTouchSlop
    private enum class Mode { BALL, INPUT, CONTROLS, EDGE }

    private var panel: FloatingDialog? = null
    private var status by mutableStateOf(TaskStatus.IDLE)
    private var style by mutableStateOf(prefs.style.value)
    private var draft by mutableStateOf("")
    private var sleeping = false
    private var voiceRequest: String? = null
    private var restoreInput = false
    private fun dp(value: Int) = (value * service.resources.displayMetrics.density).roundToInt()

    fun update(next: TaskStatus, appearance: FloatingStyle) {
        val previous = status
        val restyle = style != appearance
        status = next
        style = appearance
        val current = panel
        when {
            sleeping || guard?.isKeyguardLocked == true || (!style.enabled && !next.active) -> hide()
            next.active && (current == null || !previous.active ||
                (next != previous && next != TaskStatus.RUNNING && current.mode == Mode.EDGE)) -> present(Mode.CONTROLS)
            current == null || previous.active != next.active -> present(
                if (prefs.tucked || previous.active && style.autoHide) Mode.EDGE else Mode.BALL
            )
            restyle && !status.active && current.mode == Mode.EDGE -> present(Mode.BALL)
            else -> {
                current.place()
                if (restyle) current.scheduleTuck()
            }
        }
    }

    fun screenOff() {
        sleeping = true
        hide()
    }

    fun refresh() {
        sleeping = false
        panel?.dismiss()
        panel = null
        update(status, style)
    }

    fun hide() {
        val old = panel
        panel = null
        old?.dismiss()
        voiceRequest = null
        draft = ""
    }

    private fun present(mode: Mode) {
        if (sleeping || guard?.isKeyguardLocked == true) return
        val old = panel
        panel = null
        old?.dismiss()
        if (mode == Mode.EDGE || mode == Mode.BALL) prefs.tucked = mode == Mode.EDGE
        val next = FloatingDialog(mode)
        panel = next
        try {
            next.show()
            next.place()
            next.scheduleTuck()
        } catch (_: WindowManager.BadTokenException) {
            // 服务断开与窗口添加可在同一帧发生。
            hide()
        }
    }

    private fun record() {
        if (status.active || sleeping || guard?.isKeyguardLocked == true) return
        val token = java.util.UUID.randomUUID().toString()
        voiceRequest = token
        restoreInput = panel?.mode == Mode.INPUT
        if (panel?.mode != Mode.EDGE) present(Mode.EDGE)
        val request = VoiceCaptureActivity.intent(service, draft.length, token)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        try {
            service.startActivity(request)
        } catch (_: SecurityException) {
            voiceRequest = null
            openApp()
        }
    }

    fun finishRecording(token: String, transcript: String?) {
        if (voiceRequest != token) return
        voiceRequest = null
        if (status.active || sleeping || !style.enabled || guard?.isKeyguardLocked == true) return
        if (!transcript.isNullOrBlank()) draft = appendTranscript(draft, transcript)
        if (transcript != null || restoreInput) present(Mode.INPUT)
    }

    private fun openApp() {
        present(Mode.EDGE)
        runtime.taskPageRequests.trySend(Unit)
        service.startActivity(Intent(service, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
    }

    private inner class FloatingDialog(val mode: Mode) : ComponentDialog(service, R.style.Theme_NavisOverlay) {
        private val editing = mode == Mode.INPUT
        private val tucked = mode == Mode.EDGE
        private val shrink = Runnable {
            if (panel === this && !drag && !status.active && style.autoHide) present(Mode.EDGE)
        }

        fun scheduleTuck() {
            surface.decorView.removeCallbacks(shrink)
            if (mode == Mode.BALL && style.autoHide) surface.decorView.postDelayed(shrink, 3200)
        }

        private fun requestVoice() {
            // Compose finishes long-press haptics on the current node before we replace its window.
            surface.decorView.post {
                if (panel === this && !drag) record()
            }
        }

        private fun toggle() {
            if (panel !== this) return
            present(when {
                editing || mode == Mode.CONTROLS -> Mode.EDGE
                status.active -> Mode.CONTROLS
                else -> Mode.INPUT
            })
        }

        private val surface = requireNotNull(window)
        private var dock: ValueAnimator? = null
        private var downX = 0f
        private var downY = 0f
        private var initialX = 0
        private var initialY = 0
        private var drag = false
        private var canDrag = false
        private var positioned = false
        private var maxX = 0
        private var maxY = 0
        private var fullY = 0
        private var imeBottom = 0

        init {
            surface.setType(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            surface.setGravity(Gravity.TOP or Gravity.START)
            surface.clearFlags(LayoutParams.FLAG_DIM_BEHIND)
            surface.addFlags(LayoutParams.FLAG_NOT_TOUCH_MODAL)
            if (editing) {
                surface.addFlags(LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
                surface.setSoftInputMode(LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            } else {
                surface.addFlags(LayoutParams.FLAG_NOT_FOCUSABLE)
                // 收起时只保留边缘小窗，普通键盘可以覆盖它，避免压在字母键上。
                if (!status.active) surface.addFlags(LayoutParams.FLAG_ALT_FOCUSABLE_IM)
            }
            surface.setBackgroundDrawable(GradientDrawable().apply {
                cornerRadius = dp(if (editing) 28 else 48).toFloat()
                setColor(Color.TRANSPARENT)
            })
            setCancelable(false)
            onBackPressedDispatcher.addCallback(this) { if (editing) toggle() }
            val view = ComposeView(context).apply {
                setContent {
                    NavisTheme {
                        FloatingPanel(runtime, style, status, editing, tucked, prefs.onRight,
                            Build.VERSION.SDK_INT >= 31 && wm.isCrossWindowBlurEnabled, draft, { draft = it },
                            toggle = { toggle() }, open = { openApp() }, record = { requestVoice() },
                            submit = { error ->
                                if (runtime.startInstruction(draft, onError = error)) draft = ""
                            })
                    }
                }
                addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                    if (panel === this@FloatingDialog && (r - l != or - ol || b - t != ob - ot)) {
                        place()
                        // 仅侧边把手截获系统返回手势，不扩大透明触摸区域。
                        if (tucked) systemGestureExclusionRects = listOf(Rect(0, 0, r - l, b - t))
                    }
                }
            }
            setContentView(view)
            // The overlay receives clipped insets. Use the display's IME bounds to keep the
            // handle above the keyboard and restore its saved height as soon as it closes.
            surface.decorView.setOnApplyWindowInsetsListener { decor, insets ->
                val bottom = if (insets.isVisible(WindowInsets.Type.ime())) {
                    wm.currentWindowMetrics.windowInsets.getInsets(WindowInsets.Type.ime()).bottom
                } else 0
                if (bottom != imeBottom) {
                    imeBottom = bottom
                    decor.post { if (panel === this@FloatingDialog) place() }
                }
                decor.onApplyWindowInsets(insets)
            }
            // Create the decor view before applying blur; the panel also has a solid tint fallback.
            if (!tucked && (editing || status.active) && Build.VERSION.SDK_INT >= 31) {
                surface.setBackgroundBlurRadius(dp(if (editing) 24 else 14))
            }
            if (tucked) view.translationX = dp(18) * (if (prefs.onRight) 1f else -1f)
            view.scaleX = if (editing) .88f else .8f
            view.scaleY = if (editing) .76f else .8f
            view.alpha = .2f
            view.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f).setInterpolator(DecelerateInterpolator())
                .setDuration(200).start()
        }

        fun place() {
            val metrics = wm.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val width = metrics.bounds.width() - bars.left - bars.right
            val height = metrics.bounds.height() - bars.top - bars.bottom
            val inset = if (tucked) 0 else dp(10)
            val p = surface.attributes
            val view = surface.decorView
            p.width = when {
                tucked -> dp(style.size / 2 + 6)
                editing -> minOf(width - inset * 2, dp(320 + (style.size - 48) * 4))
                status.active -> LayoutParams.WRAP_CONTENT
                else -> dp(style.size)
            }
            p.height = LayoutParams.WRAP_CONTENT
            p.alpha = when {
                editing || status.active -> 1f
                else -> style.opacity / 100f
            }
            maxX = (width - if (p.width > 0) p.width else view.width).coerceAtLeast(0)
            fullY = (height - view.height).coerceAtLeast(0)
            val clearance = if (imeBottom > bars.bottom) imeBottom - bars.bottom + dp(6) else 0
            maxY = (fullY - clearance).coerceAtLeast(0)
            // 手动移动后，输入换行只修正越界部分，保留面板在指尖放下的位置。
            if (!positioned) {
                p.x = if (prefs.onRight) maxX - inset else inset
                val fraction = if (editing) minOf(.26f, prefs.heightFraction) else prefs.heightFraction
                p.y = (fullY * fraction).roundToInt()
            }
            p.x = p.x.coerceIn(0, maxX)
            p.y = p.y.coerceIn(0, maxY)
            surface.attributes = p
        }

        private fun move(x: Int, y: Int) {
            val p = surface.attributes
            p.x = x.coerceIn(0, maxX)
            p.y = y.coerceIn(0, maxY)
            surface.attributes = p
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (panel !== this) return true
            // Android can coalesce MOVE events. Include the final pointer position before snapping.
            if (canDrag && (event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_UP)) {
                val dx = (event.rawX - downX).roundToInt()
                val dy = (event.rawY - downY).roundToInt()
                if (!drag && dx * dx + dy * dy > slop * slop) {
                    drag = true
                    val cancel = MotionEvent.obtain(event)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
                if (drag) {
                    positioned = editing
                    move(initialX + dx, initialY + dy)
                    if (event.actionMasked == MotionEvent.ACTION_MOVE) return true
                }
            }
            val p = surface.attributes
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    if (editing) toggle()
                    return true
                }
                MotionEvent.ACTION_DOWN -> {
                    surface.decorView.removeCallbacks(shrink)
                    dock?.cancel()
                    canDrag = !editing || event.y <= dp(28)
                    drag = false
                    downX = event.rawX
                    downY = event.rawY
                    initialX = p.x
                    initialY = p.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (drag) {
                        drag = false
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        val right = p.x > maxX / 2
                        val inward = if (prefs.onRight) -dx else dx
                        val released = event.actionMasked == MotionEvent.ACTION_UP
                        val push = released && abs(dx) > dp(if (editing) 56 else 16) &&
                            abs(dx) > abs(dy) && ((p.x == 0 && dx < 0) || (p.x == maxX && dx > 0))
                        if (editing) {
                            if (push) {
                                prefs.dock(dx > 0, prefs.heightFraction)
                                present(Mode.EDGE)
                            }
                            return true
                        }
                        val side = if (tucked && inward < dp(22)) prefs.onRight else right
                        prefs.dock(side, p.y / fullY.coerceAtLeast(1).toFloat())
                        if (tucked && released && inward >= dp(22)) {
                            present(if (status.active) Mode.CONTROLS else Mode.BALL)
                        } else if (push && !tucked) {
                            present(Mode.EDGE)
                        } else {
                            val margin = if (tucked) 0 else dp(10)
                            val end = if (side) maxX - margin else margin
                            dock = ValueAnimator.ofInt(p.x, end).apply {
                                duration = 210
                                interpolator = DecelerateInterpolator()
                                addUpdateListener { move(it.animatedValue as Int, p.y) }
                                start()
                            }
                            scheduleTuck()
                        }
                        return true
                    }
                    scheduleTuck()
                }
            }
            return super.dispatchTouchEvent(event)
        }

        override fun dismiss() {
            surface.decorView.removeCallbacks(shrink)
            dock?.cancel()
            if (editing) surface.insetsController?.hide(WindowInsets.Type.ime())
            super.dismiss()
        }
    }
}
