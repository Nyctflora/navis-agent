package dev.navis.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.navis.agent.service.NavisAccessibilityService
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.IntOffset
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.navis.agent.R
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.navis.agent.runtime.NavisRuntime

internal enum class Route(val title: String, val icon: Int = 0) {
    Tasks("任务", R.drawable.ic_task),
    Live("对话", R.drawable.ic_voice),
    Settings("设置", R.drawable.ic_tune),
    Scope("允许操作的应用"), Result("任务结果"), Access("权限管理"),
    Offline("本机模型"), Cloud("云端模型"), Vision("图像识别"), Speech("实时对话"),
    Floating("悬浮窗"), Privacy("数据与请求"), Updates("版本更新"), History("更新日志"), Debug("开发工具")
}

private val tabs = listOf(Route.Tasks, Route.Live, Route.Settings)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NavisShell(runtime: NavisRuntime) {
    val context = LocalContext.current
    val short = LocalWindowInfo.current.containerSize.height < with(LocalDensity.current) { 430.dp.toPx() }
    val pager = rememberPagerState { tabs.size }
    val tab = tabs[pager.currentPage]
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var stack by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val page = stack.lastOrNull()?.let { Route.valueOf(it) } ?: tab
    val holder = rememberSaveableStateHolder()
    fun open(route: Route) {
        if (route in tabs) {
            focus.clearFocus()
            scope.launch { pager.animateScrollToPage(tabs.indexOf(route)) }
            stack = emptyList()
        } else if (route != page) stack = stack + route.name
    }
    fun back() {
        if (stack.isEmpty()) open(Route.Tasks)
        else {
            stack = stack.dropLast(1)
            holder.removeState(page.name)
        }
    }

    LaunchedEffect(pager) {
        snapshotFlow { pager.currentPage }.collect { focus.clearFocus() }
    }
    BackHandler(stack.isNotEmpty() || tab != Route.Tasks) { back() }
    LaunchedEffect(runtime.taskPageRequests) {
        for (request in runtime.taskPageRequests) open(Route.Tasks)
    }
    LaunchedEffect(runtime) {
        runtime.directory.load()
        runtime.coordinator.state.map { it.status.needsInput }.distinctUntilChanged().collect { waiting ->
            if (waiting) open(Route.Tasks)
        }
    }
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        AmbientBackground()
        Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                if (!short || !WindowInsets.isImeVisible) {
                    Row(Modifier.fillMaxWidth().heightIn(min = if (short) 50.dp else 68.dp).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        if (stack.isNotEmpty()) {
                            IconButton(onClick = ::back) { Glyph(R.drawable.ic_back, "返回") }
                        } else Spacer(Modifier.width(10.dp))
                        if (page == Route.Tasks) {
                            Glyph(R.drawable.ic_cursor, tint = colors.primary, size = 30)
                            Spacer(Modifier.width(7.dp))
                        }
                        Text(if (page == Route.Tasks) "Navis" else page.title, Modifier.weight(1f),
                            fontSize = if (stack.isEmpty()) 26.sp else 20.sp, letterSpacing = (-0.5).sp,
                            fontWeight = FontWeight.Bold)
                        if (page == Route.Tasks) {
                            val connected by NavisAccessibilityService.isConnectedFlow.collectAsStateWithLifecycle()
                            Row(Modifier.heightIn(min = 48.dp).clip(CircleShape).clickable { open(Route.Access) }
                                .padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Dot(connected)
                                Text(if (connected) "已连接" else "未连接", fontSize = 14.sp, maxLines = 1)
                            }
                        }
                        if (page == Route.Tasks || page == Route.Settings) {
                            IconButton(onClick = { context.openRepository() }) {
                                Box(Modifier.size(40.dp).background(colors.surface.copy(.74f), CircleShape),
                                    contentAlignment = Alignment.Center) {
                                    Glyph(R.drawable.ic_github, "GitHub", size = 22)
                                }
                            }
                        }
                    }
                }
                Box(Modifier.weight(1f)) {
                    if (stack.isEmpty()) {
                        HorizontalPager(pager, Modifier.fillMaxSize(), key = { tabs[it].name }) { index ->
                            val route = tabs[index]
                            holder.SaveableStateProvider(route.name) {
                                when (route) {
                                    Route.Tasks -> TaskHomeScreen(runtime, ::open)
                                    Route.Live -> LiveSessionScreen(runtime, ::open)
                                    else -> SettingsScreen(runtime, ::open)
                                }
                            }
                        }
                    } else holder.SaveableStateProvider(page.name) {
                        when (page) {
                            Route.Floating -> FloatingScreen(runtime, ::open)
                            Route.Tasks, Route.Live, Route.Settings -> Unit
                            Route.Scope -> ScopeScreen(runtime, ::back)
                            Route.Result -> ResultScreen(runtime, ::back)
                            Route.Access -> AccessScreen()
                            Route.Cloud, Route.Vision, Route.Speech -> EndpointScreen(page, runtime)
                            Route.Offline -> OfflineScreen(runtime)
                            Route.Privacy -> PrivacyScreen(runtime)
                            Route.Updates -> UpdatesScreen(runtime.updates, ::open)
                            Route.History -> ChangelogScreen()
                            Route.Debug -> if (runtime.debugTools.isDebugToolsEnabled) {
                                Page { runtime.debugTools.DebugLabContent(runtime) }
                            }
                        }
                    }
                }
                if (stack.isEmpty() && !WindowInsets.isImeVisible) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { TabBar(pager, ::open) }
                }
            }
        }
    }
}

@Composable
private fun TabBar(pager: PagerState, onSelect: (Route) -> Unit) {
    val choose by rememberUpdatedState(onSelect)
    Surface(
        Modifier.padding(horizontal = 15.dp, vertical = 12.dp).widthIn(max = 308.dp).fillMaxWidth()
            .shadow(12.dp, CircleShape, ambientColor = colors.primary.copy(.24f), spotColor = colors.onSurface.copy(.16f))
            .border(1.dp, colors.surface.copy(.92f), CircleShape),
        shape = CircleShape, color = colors.surface.copy(.9f)
    ) {
        BoxWithConstraints(Modifier.padding(5.dp).selectableGroup().pointerInput(pager) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                var target = pager.currentPage
                var scrubbing = false
                // 先判定滑动，再接管点击；快速划过时也要读取抬手位置，避免停在中间页。
                try {
                    while (true) {
                        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
                        val dx = change.position.x - down.position.x
                        if (abs(dx) > viewConfiguration.touchSlop) scrubbing = true
                        if (scrubbing) {
                            change.consume()
                            val page = (change.position.x * tabs.size / size.width - .5f)
                                .coerceIn(0f, tabs.lastIndex.toFloat())
                            target = page.roundToInt()
                            if (change.pressed) pager.requestScrollToPage(target, page - target)
                        }
                        if (!change.pressed) break
                    }
                } finally {
                    if (scrubbing) choose(tabs[target])
                }
            }
        }) {
            val width = maxWidth / tabs.size
            // 指示器直接跟随分页偏移，松手与回弹沿用同一条动画曲线。
            Box(Modifier.offset {
                IntOffset((width.toPx() * (pager.currentPage + pager.currentPageOffsetFraction)).roundToInt(), 0)
            }.width(width).height(48.dp).background(colors.onSurface, CircleShape))
            val selectedInk = colors.surface
            // 移动中的胶囊只反色覆盖到的图标和文字，跨页拖动时不会出现白字贴白底。
            Row(Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
                drawContent()
                val offset = width.toPx() * (pager.currentPage + pager.currentPageOffsetFraction)
                drawRoundRect(selectedInk, Offset(offset, 0f), Size(width.toPx(), size.height),
                    CornerRadius(size.height / 2f), blendMode = BlendMode.SrcAtop)
            }) {
                tabs.forEachIndexed { index, route ->
                    val active = pager.currentPage == index
                    val tint = colors.onSurfaceVariant
                    Row(
                        Modifier.weight(1f).height(48.dp).clip(CircleShape)
                            .selectable(active, role = Role.Tab) { onSelect(route) },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally)
                    ) {
                        if (LocalDensity.current.fontScale < 1.35f || width > 97.dp) {
                            Glyph(route.icon, tint = tint, size = 20)
                        }
                        Text(route.title, color = tint, fontSize = 14.sp, maxLines = 1,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                    }
                }
            }
        }
    }
}
