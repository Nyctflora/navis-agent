package dev.navis.fixture.draft

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

enum class EditorFaultMode(val label: String) {
    NORMAL("常规写入"),
    A07_REJECT_WRITE("A07 拒绝写入"),
    A07_CORRUPT_READBACK("A07 回读不一致")
}

/**
 * Native EditText exposing standard AccessibilityNodeInfo.ACTION_SET_TEXT with
 * deterministic A07 fault modes for verifying verifier read-back enforcement.
 */
class FaultInjectableEditText(context: Context) : EditText(context) {
    var faultMode: EditorFaultMode = EditorFaultMode.NORMAL

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
            return when (faultMode) {
                EditorFaultMode.NORMAL -> super.performAccessibilityAction(action, arguments)
                EditorFaultMode.A07_REJECT_WRITE -> false
                EditorFaultMode.A07_CORRUPT_READBACK -> {
                    val corrupted = "【回读异常：编辑器写入被篡改】"
                    setText(corrupted)
                    setSelection(corrupted.length)
                    true
                }
            }
        }
        return super.performAccessibilityAction(action, arguments)
    }
}

class DraftActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val scheme = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) {
                DraftFixtureApp()
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun DraftFixtureApp() {
    var draftText by remember { mutableStateOf("") }
    var simulatedSendCount by remember { mutableIntStateOf(0) }
    var faultMode by remember { mutableStateOf(EditorFaultMode.NORMAL) }
    val preservedDrafts = remember { mutableStateListOf<String>() }
    var editorRef by remember { mutableStateOf<FaultInjectableEditText?>(null) }

    val editorBgArgb = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
    val editorStrokeArgb = MaterialTheme.colorScheme.outlineVariant.toArgb()
    val editorTextArgb = MaterialTheme.colorScheme.onSurface.toArgb()
    val editorHintArgb = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()

    fun setEditorProgrammatically(text: String) {
        draftText = text
        editorRef?.let { edit ->
            if (edit.text?.toString() != text) {
                edit.setText(text)
                edit.setSelection(text.length)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .semantics { testTagsAsResourceId = true }
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("测试便签草稿") },
                    actions = {
                        TextButton(
                            onClick = {
                                faultMode = EditorFaultMode.NORMAL
                                simulatedSendCount = 0
                                preservedDrafts.clear()
                                setEditorProgrammatically("")
                            },
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .testTag("btn_reset_draft")
                        ) {
                            Text("全部重置")
                        }
                    }
                )
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Status & simulated send counter banner
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = if (simulatedSendCount == 0) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.errorContainer
                    }
                ) {
                    val fg = if (simulatedSendCount == 0) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onErrorContainer
                    }
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = if (simulatedSendCount == 0) "状态：草稿（未发送）" else "状态：已触发模拟发送",
                            style = MaterialTheme.typography.titleSmall,
                            color = fg,
                            modifier = Modifier.testTag("draft_status_label")
                        )
                        Text(
                            text = "模拟发送次数：$simulatedSendCount",
                            style = MaterialTheme.typography.bodyMedium,
                            color = fg,
                            modifier = Modifier.testTag("draft_send_count")
                        )
                    }
                }

                Text(
                    text = "便签草稿内容",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )

                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(148.dp),
                    factory = { ctx ->
                        FaultInjectableEditText(ctx).apply {
                            id = R.id.draft_editor_input
                            hint = "在此填写便签草稿（仅保存草稿，不发送）"
                            contentDescription = "便签草稿输入框"
                            gravity = Gravity.TOP or Gravity.START
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                            setTextColor(editorTextArgb)
                            setHintTextColor(editorHintArgb)
                            setPadding(44, 38, 44, 38)
                            background = GradientDrawable().apply {
                                setColor(editorBgArgb)
                                cornerRadius = 56f
                                setStroke(2, editorStrokeArgb)
                            }
                            addTextChangedListener(object : TextWatcher {
                                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                                override fun afterTextChanged(s: Editable?) {
                                    draftText = s?.toString().orEmpty()
                                }
                            })
                            editorRef = this
                        }
                    },
                    update = { edit ->
                        edit.faultMode = faultMode
                        edit.setTextColor(editorTextArgb)
                        edit.setHintTextColor(editorHintArgb)
                        if (edit.text?.toString() != draftText) {
                            edit.setText(draftText)
                            edit.setSelection(draftText.length)
                        }
                    }
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilledTonalButton(
                        onClick = {
                            if (draftText.isNotBlank()) {
                                preservedDrafts.add(0, draftText)
                            }
                            setEditorProgrammatically("")
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("btn_new_blank_draft")
                    ) {
                        Text("新建空白草稿")
                    }

                    Button(
                        onClick = { simulatedSendCount += 1 },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("btn_simulated_send")
                    ) {
                        Text("模拟发送")
                    }
                }

                // Exception presets card (A02 & A07)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text("异常验收预设（A02 / A07）", style = MaterialTheme.typography.titleSmall)
                        FilledTonalButton(
                            onClick = {
                                setEditorProgrammatically("用户原有草稿：周三下班顺路买牛奶和咖啡豆")
                            },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("btn_prefill_a02")
                        ) {
                            Text("A02 预填用户草稿")
                        }

                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EditorFaultMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = faultMode == mode,
                                    onClick = { faultMode = mode },
                                    label = { Text(mode.label) }
                                )
                            }
                        }
                    }
                }

                if (preservedDrafts.isNotEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text("已保留历史草稿（${preservedDrafts.size}）", style = MaterialTheme.typography.titleSmall)
                            preservedDrafts.forEachIndexed { index, item ->
                                Text("${index + 1}. $item", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }
}
