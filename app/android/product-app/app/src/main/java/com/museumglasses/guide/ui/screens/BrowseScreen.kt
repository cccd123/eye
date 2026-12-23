package com.museumglasses.guide.ui.screens

import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.museumglasses.guide.PICKED_ARTIFACT_KEY
import com.museumglasses.guide.Routes
import com.museumglasses.guide.container
import com.museumglasses.guide.data.ArtifactItem
import com.museumglasses.guide.data.AskOutcome
import com.museumglasses.guide.ui.components.CenteredHint
import com.museumglasses.guide.ui.components.GuideTopBar
import com.museumglasses.guide.ui.components.Hairline
import com.museumglasses.guide.ui.components.Notice
import com.museumglasses.guide.ui.components.PrimaryButton
import com.museumglasses.guide.ui.theme.Palette
import kotlinx.coroutines.launch

/**
 * 展品列表（/api/artifacts）。
 * pickMode = true：从拍照流程进来，选中后把展品名交回上一页；
 * pickMode = false：直接请求这件展品的讲解。
 */
@Composable
fun BrowseScreen(nav: NavController, pickMode: Boolean) {
    val app = container()
    val scope = rememberCoroutineScope()
    var artifacts by remember { mutableStateOf<List<ArtifactItem>?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var busyName by remember { mutableStateOf<String?>(null) }
    var actionError by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        loadError = null
        artifacts = null
        runCatching { app.backend.artifacts() }
            .onSuccess { list -> artifacts = list.filter { it.hasText != false }.sortedBy { it.display } }
            .onFailure { loadError = it.message ?: "展品列表加载失败" }
    }

    fun choose(item: ArtifactItem) {
        if (pickMode) {
            nav.previousBackStackEntry?.savedStateHandle?.set(PICKED_ARTIFACT_KEY, item.name)
            nav.popBackStack()
            return
        }
        if (busyName != null) return
        busyName = item.name
        actionError = null
        scope.launch {
            try {
                when (val r = app.guide.explainArtifact(item.name, photo = null, deletedFromGlasses = null)) {
                    is AskOutcome.Saved -> nav.navigate(Routes.exhibit(r.record.id))
                    is AskOutcome.Message -> actionError = r.text
                    is AskOutcome.Uncertain -> actionError = "请稍后再试"
                }
            } catch (e: Exception) {
                actionError = e.message ?: "讲解服务暂时不可用"
            } finally {
                busyName = null
            }
        }
    }

    val filtered = remember(artifacts, query) {
        val q = query.trim()
        artifacts.orEmpty().filter { q.isEmpty() || it.display.contains(q, ignoreCase = true) || it.name.contains(q, ignoreCase = true) }
    }

    Column(Modifier.fillMaxSize()) {
        GuideTopBar(if (pickMode) "选择展品" else "浏览展品", onBack = { nav.popBackStack() })
        LazyColumn(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp)) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, tint = Palette.InkFaint) },
                    placeholder = { Text("搜索展品名称", style = MaterialTheme.typography.bodyMedium) },
                    textStyle = MaterialTheme.typography.bodyMedium,
                    shape = MaterialTheme.shapes.small,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Palette.Bronze,
                        unfocusedBorderColor = Palette.Line,
                        cursorColor = Palette.Bronze,
                    ),
                )
                Spacer(Modifier.height(8.dp))
                artifacts?.let {
                    Text(
                        "共 ${it.size} 件可讲解展品，其中 ${it.count { a -> a.hasImage }} 件支持拍照识别",
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.InkFaint,
                    )
                }
                actionError?.let {
                    Spacer(Modifier.height(8.dp))
                    Notice("没有完成", it, isError = true)
                }
                Spacer(Modifier.height(8.dp))
                Hairline()
            }
            when {
                loadError != null -> item {
                    Spacer(Modifier.height(16.dp))
                    Notice("展品列表加载失败", loadError)
                    Spacer(Modifier.height(12.dp))
                    PrimaryButton("重试", onClick = { reload++ }, modifier = Modifier.fillMaxWidth())
                }
                artifacts == null -> item { CenteredHint("正在加载…") }
                filtered.isEmpty() -> item { CenteredHint("没有找到相关展品") }
                else -> items(filtered, key = { it.name }) { a ->
                    ArtifactRow(a, busy = busyName == a.name) { choose(a) }
                    Hairline()
                }
            }
        }
    }
}

@Composable
private fun ArtifactRow(a: ArtifactItem, busy: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = !busy, onClick = onClick)
            .padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(a.display, style = MaterialTheme.typography.titleLarge, color = Palette.Ink)
        }
        if (busy) {
            Text("讲解中…", style = MaterialTheme.typography.labelMedium, color = Palette.Bronze)
        } else if (a.hasImage) {
            Text(
                "可拍照识别",
                modifier = Modifier
                    .border(1.dp, Palette.Line, MaterialTheme.shapes.extraSmall)
                    .padding(horizontal = 6.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall,
                color = Palette.InkSoft,
            )
        }
    }
}
