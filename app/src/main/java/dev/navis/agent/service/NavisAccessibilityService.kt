package dev.navis.agent.service

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.content.res.Configuration
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.navis.agent.perception.ObservationSnapshot
import dev.navis.agent.runtime.NavisRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/** 衔接系统无障碍事件、界面快照和任务控制，断开后暂停执行。 */
class NavisAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var snapshotBuilder: AccessibilitySnapshotBuilder
    private var overlayManager: OverlayControlManager? = null
    private var stateCollectorJob: Job? = null

    private val lastEventTimeMs = AtomicLong(0L)

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_USER_PRESENT) {
                overlayManager?.refresh()
            } else if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                overlayManager?.screenOff()
                NavisRuntime.getOrInit(applicationContext)
                    .coordinator
                    .onExternalInterrupt("设备已锁屏，任务自动暂停，解锁后请手动确认恢复。")
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        snapshotBuilder = AccessibilitySnapshotBuilder(this)
        instance = this
        _isConnectedFlow.value = true

        val runtime = NavisRuntime.getOrInit(applicationContext)
        overlayManager?.hide()
        overlayManager = OverlayControlManager(this, runtime)
        runCatching {
            registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
                addAction(Intent.ACTION_USER_PRESENT)
            })
        }
        stateCollectorJob?.cancel()
        stateCollectorJob = serviceScope.launch {
            launch {
                runtime.coordinator.state.map { it.status }.distinctUntilChanged()
                    .combine(runtime.floating.style) { status, style -> status to style }
                    .collect { (status, style) ->
                        overlayManager?.update(status, style)
                        if (style.enabled && !runtime.directory.state.value.loaded) runtime.directory.load()
                    }
            }
            runtime.coordinator.state.distinctUntilChangedBy { it.status to it.stepsExecuted }.collect {
                AgentControlNotification.update(applicationContext, it)
            }
        }
    }

    internal fun finishRecording(token: String, transcript: String?) {
        overlayManager?.finishRecording(token, transcript)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayManager?.refresh()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (pkg == applicationContext.packageName) return
        lastEventTimeMs.set(SystemClock.uptimeMillis())
    }

    override fun onInterrupt() {
        NavisRuntime.getOrInit(applicationContext)
            .coordinator
            .onExternalInterrupt("系统中断了无障碍服务，任务已暂停。")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        handleDisconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        handleDisconnect()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleDisconnect() {
        stateCollectorJob?.cancel()
        overlayManager?.hide()
        overlayManager = null
        runCatching { unregisterReceiver(screenOffReceiver) }
        if (instance !== this) return
        instance = null
        _isConnectedFlow.value = false
        NavisRuntime.getOrInit(applicationContext)
            .coordinator
            .onExternalInterrupt("无障碍服务已断开，请重新启用后点击继续恢复执行。")
    }

    fun captureCurrentObservation(excludePackageName: String?): ObservationSnapshot? {
        if (!::snapshotBuilder.isInitialized) return null
        return snapshotBuilder.capture(excludePackageName = excludePackageName)
    }

    /** 按最后一次界面变化计算静默期，持续动画也只等待到调用方规定的截止时间。 */
    suspend fun awaitUiSettle(timeoutMs: Long = 850L) {
        val start = SystemClock.uptimeMillis()
        val deadline = start + timeoutMs
        while (true) {
            val readyAt = maxOf(start + 140L, lastEventTimeMs.get() + 110L)
            val remaining = minOf(deadline, readyAt) - SystemClock.uptimeMillis()
            if (remaining <= 0L) return
            delay(remaining)
        }
    }

    companion object {
        @Volatile
        var instance: NavisAccessibilityService? = null
            private set

        private val _isConnectedFlow = MutableStateFlow(false)
        val isConnectedFlow: StateFlow<Boolean> = _isConnectedFlow.asStateFlow()
    }
}
