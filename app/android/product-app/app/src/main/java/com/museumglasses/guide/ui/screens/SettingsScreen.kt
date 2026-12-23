package com.museumglasses.guide.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.museumglasses.guide.BuildConfig
import com.museumglasses.guide.container
import com.museumglasses.guide.data.Persona
import com.museumglasses.guide.glasses.GlassesState
import com.museumglasses.guide.ui.components.GuideTopBar
import com.museumglasses.guide.ui.components.Hairline
import com.museumglasses.guide.ui.components.QuietButton
import com.museumglasses.guide.ui.components.SecondaryButton
import com.museumglasses.guide.ui.components.SectionLabel
import com.museumglasses.guide.ui.theme.Palette
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val app = container()
    val scope = rememberCoroutineScope()
    val settings by app.settings.settings.collectAsState(initial = null)
    val glassesState by app.glasses.state.collectAsState()
    var personas by remember { mutableStateOf<List<Persona>>(emptyList()) }
    var urlDraft by remember { mutableStateOf<String?>(null) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirm by remember { mutableStateOf<ConfirmAction?>(null) }

    LaunchedEffect(Unit) { runCatching { personas = app.backend.personas() } }
    val s = settings ?: return

    Column(Modifier.fillMaxSize()) {
        GuideTopBar("设置", onBack = onBack)
        LazyColumn(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp)) {
            item {
                Group("讲解风格")
                if (personas.isEmpty()) {
                    Text("连接讲解服务后可选择。", style = MaterialTheme.typography.bodySmall, color = Palette.InkFaint)
                }
                personas.forEach { p ->
                    Row(
                        Modifier.fillMaxWidth().clickable { scope.launch { app.settings.setPersona(p.key) } }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = s.persona == p.key,
                            onClick = { scope.launch { app.settings.setPersona(p.key) } },
                            colors = RadioButtonDefaults.colors(selectedColor = Palette.Bronze),
                        )
                        Text(p.displayName, style = MaterialTheme.typography.bodyLarge, color = Palette.Ink)
                    }
                }
            }

            item {
                Group("眼镜")
                val gs = glassesState
                Text(
                    when (gs) {
                        is GlassesState.Connected -> "已连接：${gs.name}"
                        else -> s.glassesName?.let { "已配对：$it（未连接）" } ?: "尚未配对眼镜"
                    },
                    style = MaterialTheme.typography.bodyLarge,
                    color = Palette.Ink,
                )
                Spacer(Modifier.height(12.dp))
                SecondaryButton(
                    "清空眼镜上的照片",
                    onClick = { confirm = ConfirmAction.ClearGlasses },
                    enabled = gs is GlassesState.Connected,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "删除眼镜存储里的全部文件（含以前留下的照片）。场馆租借的眼镜建议在发放和回收时各做一次。",
                    modifier = Modifier.padding(top = 6.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.InkFaint,
                )
                if (s.glassesMac != null) {
                    QuietButton("忘记这副眼镜", onClick = {
                        app.glasses.disconnect()
                        scope.launch { app.settings.forgetGlasses() }
                    }, color = Palette.Error)
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("热点兼容模式", style = MaterialTheme.typography.bodyLarge, color = Palette.Ink)
                        Text(
                            "使用调试阶段验证过的固定热点账号。仅在眼镜不接受独立账号时开启。",
                            style = MaterialTheme.typography.bodySmall,
                            color = Palette.InkFaint,
                        )
                    }
                    Switch(
                        checked = s.legacyHotspot,
                        onCheckedChange = { on -> scope.launch { app.settings.setLegacyHotspot(on) } },
                        colors = SwitchDefaults.colors(checkedTrackColor = Palette.Bronze),
                    )
                }
            }

            item {
                Group("参观")
                SecondaryButton("开始新的参观", onClick = {
                    scope.launch {
                        app.settings.newSession()
                        message = "已开始新的参观：后续追问不会接着之前的展品。"
                    }
                }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                SecondaryButton("清除本机参观记录", onClick = { confirm = ConfirmAction.ClearHistory }, modifier = Modifier.fillMaxWidth())
                message?.let {
                    Text(it, modifier = Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodySmall, color = Palette.InkSoft)
                }
            }

            item {
                Group("讲解服务")
                if (BuildConfig.BACKEND_EDITABLE) {
                    val draft = urlDraft ?: s.backendUrl
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { urlDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("后端地址（演示版）") },
                        textStyle = MaterialTheme.typography.bodyMedium,
                        shape = MaterialTheme.shapes.small,
                        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Palette.Bronze, unfocusedBorderColor = Palette.Line),
                    )
                    Row {
                        QuietButton("保存", onClick = {
                            scope.launch {
                                app.settings.setBackendUrl(draft)
                                urlDraft = null
                                testResult = "已保存"
                            }
                        })
                        QuietButton("测试连接", onClick = {
                            scope.launch {
                                testResult = "正在测试…"
                                testResult = runCatching { app.backend.health() }.fold(
                                    onSuccess = { h -> if (h.mock) "已连接（后端处于 mock 模式，讲解不是真实结果）" else "已连接" },
                                    onFailure = { e -> "连接失败：${e.message}" },
                                )
                            }
                        })
                    }
                } else {
                    Text(s.backendUrl, style = MaterialTheme.typography.bodyMedium, color = Palette.InkSoft)
                }
                testResult?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Palette.InkSoft) }
            }

            item {
                Group("关于")
                Text(
                    "版本 ${BuildConfig.VERSION_NAME}（${if (BuildConfig.BACKEND_EDITABLE) "本地演示" else "正式服务"}）",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.InkSoft,
                )
                Text(
                    "展品的年代、材质与介绍目前为模拟内容，页面上均有「（模拟）」标注。",
                    modifier = Modifier.padding(top = 4.dp, bottom = 32.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.InkFaint,
                )
            }
        }
    }

    confirm?.let { action ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(action.title, style = MaterialTheme.typography.titleLarge) },
            text = { Text(action.body, style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                QuietButton("确定", onClick = {
                    confirm = null
                    scope.launch {
                        message = when (action) {
                            ConfirmAction.ClearGlasses -> runCatching { app.glasses.clearAllFiles() }
                                .fold({ "眼镜上的文件已清空。" }, { "清空失败：${it.message}" })
                            ConfirmAction.ClearHistory -> {
                                app.history.clearAll()
                                app.settings.newSession()
                                "本机参观记录已清除。"
                            }
                        }
                    }
                }, color = Palette.Error)
            },
            dismissButton = { QuietButton("取消", onClick = { confirm = null }, color = Palette.InkSoft) },
            containerColor = Palette.WarmWhite,
        )
    }
}

private enum class ConfirmAction(val title: String, val body: String) {
    ClearGlasses("清空眼镜上的照片？", "眼镜存储里的全部照片、录音和录像都会被删除，无法恢复。"),
    ClearHistory("清除本机参观记录？", "手机上保存的照片、讲解和语音都会被删除。"),
}

@Composable
private fun Group(title: String) {
    Spacer(Modifier.height(24.dp))
    SectionLabel(title)
    Spacer(Modifier.height(8.dp))
    Hairline()
    Spacer(Modifier.height(12.dp))
}
