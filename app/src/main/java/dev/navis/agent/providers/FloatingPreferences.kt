package dev.navis.agent.providers

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 只保存外观和停靠位置；悬浮输入的内容不写入磁盘。 */
data class FloatingStyle(val enabled: Boolean = false, val size: Int = 56, val opacity: Int = 84, val autoHide: Boolean = true)

class FloatingPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("floating", Context.MODE_PRIVATE)
    private val current = MutableStateFlow(FloatingStyle(
        prefs.getBoolean("enabled", false),
        prefs.getInt("size", 56).coerceIn(48, 80),
        prefs.getInt("opacity", 84).coerceIn(30, 100),
        prefs.getBoolean("autoHide", true)
    ))
    val style = current.asStateFlow()
    var tucked: Boolean
        get() = prefs.getBoolean("tucked", false)
        set(value) { if (tucked != value) prefs.edit { putBoolean("tucked", value) } }

    val onRight get() = prefs.getBoolean("right", true)
    val heightFraction get() = prefs.getFloat("height", 0.64f).coerceIn(0f, 1f)

    fun preview(value: FloatingStyle) { current.value = value }

    fun save(value: FloatingStyle = current.value) {
        preview(value)
        prefs.edit {
            putBoolean("enabled", value.enabled)
            putInt("size", value.size)
            putInt("opacity", value.opacity)
            putBoolean("autoHide", value.autoHide)
            if (!value.enabled || !value.autoHide) remove("tucked")
        }
    }

    fun dock(right: Boolean, fraction: Float) = prefs.edit {
        putBoolean("right", right)
        putFloat("height", fraction.coerceIn(0f, 1f))
    }
}
