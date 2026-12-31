package dev.navis.agent.service

import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Color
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
    private var panel: FloatingDialog? = null
    private var status by mutableStateOf(TaskStatus.IDLE)
    private var style by mutableStateOf(prefs.style.value)
    private var draft by mutableStateOf("")
    private var editing = false
    private var sleeping = false
    private fun dp(value: Int) = (value * service.resources.displayMetrics.density).roundToInt()

    fun update(next: TaskStatus, appearance: FloatingStyle) {
        val switchMode = status.active != next.active
        status = next
        style = appearance
        if (sleeping || guard?.isKeyguardLocked == true || (!style.enabled && !status.active)) {
            hide()
        } else if (panel == null || switchMode) {
            show(false)
        } else panel?.place()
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
        panel?.dismiss()
        panel = null
        draft = ""
        editing = false
    }

    private fun show(expand: Boolean) {
        panel?.dismiss()
        editing = expand
        val next = FloatingDialog()
        panel = next
        try {
            next.show()
            next.place()
        } catch (_: WindowManager.BadTokenException) {
            // 服务断开与窗口添加可在同一帧发生。
            hide()
        }
    }

    private fun openApp() {
        if (editing) show(false)
        service.startActivity(Intent(service, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        })
    }

    private inner class FloatingDialog : ComponentDialog(service, R.style.Theme_NavisOverlay) {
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

        init {
            surface.setType(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
            surface.setGravity(Gravity.TOP or Gravity.START)
            surface.clearFlags(LayoutParams.FLAG_DIM_BEHIND)
            surface.addFlags(LayoutParams.FLAG_NOT_TOUCH_MODAL)
            if (editing) {
                surface.addFlags(LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
                surface.setSoftInputMode(LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            } else surface.addFlags(LayoutParams.FLAG_NOT_FOCUSABLE)
            surface.setBackgroundDrawable(GradientDrawable().apply {
                cornerRadius = dp(if (editing) 28 else 48).toFloat()
                setColor(Color.TRANSPARENT)
            })
            setCancelable(false)
            onBackPressedDispatcher.addCallback(this) { if (editing) show(false) }
            val view = ComposeView(context).apply {
                setContent {
                    NavisTheme {
                        FloatingPanel(runtime, style, status, editing,
                            Build.VERSION.SDK_INT >= 31 && wm.isCrossWindowBlurEnabled, draft, { draft = it },
                            toggle = { show(!editing) }, open = ::openApp,
                            submit = { offline ->
                                if (runtime.startInstruction(draft, offline)) draft = ""
                            })
                    }
                }
                addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
                    if (r - l != or - ol || b - t != ob - ot) place()
                }
            }
            setContentView(view)
            // 设置模糊前必须先创建 DecorView；系统停用跨窗口模糊时保留渐变与高光。
            if (Build.VERSION.SDK_INT >= 31) surface.setBackgroundBlurRadius(dp(if (editing) 24 else 14))
            view.scaleX = if (editing) .88f else .8f
            view.scaleY = if (editing) .76f else .8f
            view.alpha = .2f
            view.animate().scaleX(1f).scaleY(1f).alpha(1f).setInterpolator(DecelerateInterpolator())
                .setDuration(200).start()
        }

        fun place() {
            val metrics = wm.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            val width = metrics.bounds.width() - bars.left - bars.right
            val height = metrics.bounds.height() - bars.top - bars.bottom
            val inset = dp(10)
            val p = surface.attributes
            val view = surface.decorView
            p.width = when {
                editing -> minOf(width - inset * 2, dp(320 + (style.size - 48) * 4))
                status.active -> LayoutParams.WRAP_CONTENT
                else -> dp(style.size)
            }
            p.height = LayoutParams.WRAP_CONTENT
            p.alpha = if (editing || status.active) 1f else style.opacity / 100f
            maxX = (width - if (p.width > 0) p.width else view.width).coerceAtLeast(0)
            maxY = (height - view.height).coerceAtLeast(0)
            // 手动移动后，输入换行只修正越界部分，保留面板在指尖放下的位置。
            if (!positioned) {
                p.x = if (prefs.onRight) maxX - inset else inset
                val fraction = if (editing) minOf(.26f, prefs.heightFraction) else prefs.heightFraction
                p.y = (maxY * fraction).roundToInt()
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
            val p = surface.attributes
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    if (editing) show(false)
                    return true
                }
                MotionEvent.ACTION_DOWN -> {
                    dock?.cancel()
                    canDrag = !editing || event.y <= dp(28)
                    drag = false
                    downX = event.rawX
                    downY = event.rawY
                    initialX = p.x
                    initialY = p.y
                }
                MotionEvent.ACTION_MOVE -> if (canDrag) {
                    val dx = (event.rawX - downX).roundToInt()
                    val dy = (event.rawY - downY).roundToInt()
                    if (!drag && dx * dx + dy * dy > slop * slop) {
                        drag = true
                        // 超过系统触摸阈值后撤销子控件的点击，防止拖动时误发任务。
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (drag) {
                        positioned = editing
                        move(initialX + dx, initialY + dy)
                        return true
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (drag) {
                    drag = false
                    if (!editing) {
                        val right = p.x > maxX / 2
                        prefs.dock(right, p.y / maxY.coerceAtLeast(1).toFloat())
                        dock = ValueAnimator.ofInt(p.x, if (right) maxX - dp(10) else dp(10)).apply {
                            duration = 210
                            interpolator = DecelerateInterpolator()
                            addUpdateListener { move(it.animatedValue as Int, p.y) }
                            start()
                        }
                    }
                    return true
                }
            }
            return super.dispatchTouchEvent(event)
        }

        override fun dismiss() {
            dock?.cancel()
            if (editing) surface.insetsController?.hide(WindowInsets.Type.ime())
            super.dismiss()
        }
    }
}
