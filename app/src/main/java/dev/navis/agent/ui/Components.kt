package dev.navis.agent.ui

import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.navis.agent.R
import dev.navis.agent.update.Project

internal val colors @Composable get() = MaterialTheme.colorScheme

internal fun Context.open(intent: Intent) {
    runCatching { startActivity(intent) }.onFailure {
        Toast.makeText(this, "系统无法打开此页面", Toast.LENGTH_SHORT).show()
    }
}

internal fun Context.openRepository() = open(Intent(Intent.ACTION_VIEW, Project.URL.toUri()))

@Composable
internal fun Glyph(@DrawableRes id: Int, label: String? = null, tint: Color = LocalContentColor.current, size: Int = 22) {
    Icon(painterResource(id), label, Modifier.size(size.dp), tint)
}

/** 窄屏可滚动，宽屏限制行长。标题和返回键由外层统一绘制。 */
@Composable
internal fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp)
            .padding(top = 10.dp, bottom = 32.dp),
        content = content
    )
}

@Composable
internal fun Group(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = colors.surface) {
        Column(content = content)
    }
}

@Composable
internal fun Section(title: String) {
    Text(title, Modifier.padding(start = 4.dp, top = 18.dp, bottom = 8.dp),
        color = colors.onSurfaceVariant, fontSize = 14.sp, fontWeight = FontWeight.Medium)
}

@Composable
internal fun Note(text: String, error: Boolean = false) {
    if (text.isNotBlank()) Text(text, Modifier.padding(horizontal = 4.dp, vertical = 9.dp),
        style = MaterialTheme.typography.bodySmall, lineHeight = 19.sp,
        color = if (error) colors.error else colors.onSurfaceVariant)
}

@Composable
internal fun Line(
    title: String,
    @DrawableRes icon: Int,
    value: String = "",
    action: (() -> Unit)? = null,
    end: (@Composable () -> Unit)? = null
) {
    val largeText = LocalDensity.current.fontScale > 1.15f
    Row(
        Modifier.fillMaxWidth().then(if (action == null) Modifier else Modifier.clickable(role = Role.Button, onClick = action))
            .heightIn(min = 60.dp).padding(horizontal = if (largeText) 14.dp else 18.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (largeText) 8.dp else 12.dp)
    ) {
        Glyph(icon, tint = colors.secondary, size = 21)
        // 辅助信息可以另起一行，窄屏或大字号时优先保留完整的操作名称。
        FlowRow(
            modifier = Modifier.weight(1f), horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(title, Modifier.padding(end = if (value.isEmpty()) 0.dp else 10.dp),
                fontSize = 16.sp, fontWeight = FontWeight.Medium)
            if (value.isNotEmpty()) Text(value, Modifier.widthIn(max = 150.dp), fontSize = 14.sp,
                color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (end != null) end() else if (action != null) Glyph(R.drawable.ic_right, tint = colors.outline, size = 17)
    }
}

@Composable
internal fun TaskCard(active: Boolean, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        color = colors.surface,
        border = if (active) BorderStroke(1.5.dp, colors.primary.copy(.6f))
            else BorderStroke(1.dp, colors.outlineVariant)
    ) { Column(content = content) }
}

@Composable
internal fun Toggle(title: String, icon: Int, checked: Boolean, changed: (Boolean) -> Unit) {
    Line(title, icon, action = { changed(!checked) }) {
        Switch(checked, onCheckedChange = null, colors = SwitchDefaults.colors(
            checkedTrackColor = colors.primaryContainer, checkedThumbColor = colors.onPrimaryContainer
        ))
    }
}

@Composable
internal fun PrimaryAction(text: String, enabled: Boolean = true, icon: Int? = null, onClick: () -> Unit) {
    Button(
        onClick, Modifier.fillMaxWidth().heightIn(min = 56.dp),
        enabled = enabled, shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.primaryContainer, contentColor = colors.onPrimaryContainer,
            disabledContainerColor = colors.surfaceContainer, disabledContentColor = colors.onSurfaceVariant
        )
    ) {
        Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        if (icon != null) {
            Spacer(Modifier.width(8.dp))
            Glyph(icon, size = 19)
        }
    }
}

@Composable
internal fun Dot(active: Boolean) {
    Box(Modifier.size(7.dp).background(if (active) colors.tertiary else colors.outline, CircleShape))
}
