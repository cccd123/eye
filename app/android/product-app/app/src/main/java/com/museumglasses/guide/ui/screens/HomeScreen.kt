package com.museumglasses.guide.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import coil.compose.AsyncImage
import com.museumglasses.guide.Routes
import com.museumglasses.guide.container
import com.museumglasses.guide.data.VisitRecord
import com.museumglasses.guide.glasses.GlassesState
import com.museumglasses.guide.ui.components.GuideTopBar
import com.museumglasses.guide.ui.components.Hairline
import com.museumglasses.guide.ui.components.PrimaryButton
import com.museumglasses.guide.ui.components.QuietButton
import com.museumglasses.guide.ui.components.SecondaryButton
import com.museumglasses.guide.ui.components.SectionLabel
import com.museumglasses.guide.ui.components.StatusDot
import com.museumglasses.guide.ui.theme.Palette
import com.museumglasses.guide.ui.util.glassesPermissions
import com.museumglasses.guide.ui.util.hasPermissions
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeScreen(nav: NavController) {
    val app = container()
    val context = LocalContext.current
    val glassesState by app.glasses.state.collectAsState()
    val battery by app.glasses.battery.collectAsState()
    val records by app.history.records.collectAsState()
    val settings by app.settings.settings.collectAsState(initial = null)

    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) nav.navigate(Routes.captureFromGallery(uri))
    }

    // 回到首页时，若记得上次的眼镜且未连接，自动重连一次
    LaunchedEffect(settings?.glassesMac) {
        val s = settings ?: return@LaunchedEffect
        val mac = s.glassesMac ?: return@LaunchedEffect
        if (app.glasses.state.value is GlassesState.Disconnected &&
            app.glasses.isBluetoothOn && context.hasPermissions(glassesPermissions())
        ) {
            runCatching { app.glasses.connect(mac, s.glassesName ?: "眼镜") }
        }
    }

    val connected = glassesState is GlassesState.Connected

    Column(Modifier.fillMaxSize()) {
        GuideTopBar(actions = {
            IconButton(onClick = { nav.navigate(Routes.SETTINGS) }) {
                Icon(Icons.Filled.Settings, contentDescription = "设置", tint = Palette.InkSoft)
            }
        })
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 32.dp),
        ) {
            item {
                SectionLabel("博物馆导览")
                Spacer(Modifier.height(8.dp))
                Text("今日导览", style = MaterialTheme.typography.displaySmall, color = Palette.Ink)
                Text(
                    SimpleDateFormat("M 月 d 日 EEEE", Locale.CHINA).format(Date()),
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.InkFaint,
                )
                Spacer(Modifier.height(28.dp))
            }

            item {
                GlassesStatusRow(
                    state = glassesState,
                    batteryText = battery?.let { "电量 ${it.percent}%" + if (it.charging) " · 充电中" else "" },
                    onClick = { nav.navigate(Routes.PAIRING) },
                )
                Spacer(Modifier.height(20.dp))
            }

            item {
                PrimaryButton(
                    text = if (connected) "拍照讲解" else "连接眼镜",
                    onClick = {
                        if (connected) nav.navigate(Routes.captureFromGlasses()) else nav.navigate(Routes.PAIRING)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    if (connected) "对准展品后点击，眼镜会拍下照片并取回手机，约需 15 秒。"
                    else "先连接眼镜；也可以用手机相册里的展品照片体验讲解。",
                    modifier = Modifier.padding(top = 10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.InkFaint,
                )
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SecondaryButton(
                        "相册照片",
                        onClick = { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryButton("浏览展品", onClick = { nav.navigate(Routes.browse(false)) }, modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(40.dp))
            }

            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("最近讲解", style = MaterialTheme.typography.headlineSmall, color = Palette.Ink, modifier = Modifier.weight(1f))
                    if (records.size > 5) QuietButton("全部", onClick = { nav.navigate(Routes.HISTORY) })
                }
                Spacer(Modifier.height(8.dp))
                Hairline()
                if (records.isEmpty()) {
                    Text(
                        "还没有讲解记录。",
                        modifier = Modifier.padding(vertical = 24.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.InkFaint,
                    )
                }
            }
            items(records.take(5), key = { it.id }) { r ->
                VisitRow(r) { nav.navigate(Routes.exhibit(r.id)) }
                Hairline()
            }
            item { Spacer(Modifier.windowInsetsPadding(WindowInsets.navigationBars)) }
        }
    }
}

@Composable
private fun GlassesStatusRow(state: GlassesState, batteryText: String?, onClick: () -> Unit) {
    val (dot, title, sub) = when (state) {
        is GlassesState.Connected -> Triple(Palette.Ok, "眼镜已连接", listOfNotNull(state.name, batteryText).joinToString(" · "))
        is GlassesState.Connecting -> Triple(Palette.Bronze, "正在连接眼镜", state.name)
        is GlassesState.Failed -> Triple(Palette.Error, "眼镜未连接", state.message)
        GlassesState.Disconnected -> Triple(Palette.InkFaint, "眼镜未连接", "点此配对")
    }
    Row(
        Modifier
            .fillMaxWidth()
            .background(Palette.Paper)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(dot)
        Column(Modifier.padding(start = 12.dp).weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Palette.Ink)
            if (sub.isNotBlank()) Text(sub, style = MaterialTheme.typography.bodySmall, color = Palette.InkSoft, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text("管理", style = MaterialTheme.typography.labelMedium, color = Palette.Bronze)
    }
}

@Composable
fun VisitRow(r: VisitRecord, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(60.dp).background(Palette.Paper)) {
            if (r.photoPath != null) {
                AsyncImage(
                    model = File(r.photoPath),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        Column(Modifier.padding(start = 16.dp).weight(1f)) {
            Text(
                r.artifactDisplay ?: r.artifactName ?: "未命名展品",
                style = MaterialTheme.typography.titleLarge,
                color = Palette.Ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                SimpleDateFormat("HH:mm", Locale.US).format(Date(r.createdAt)) + (r.personaZh?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = Palette.InkFaint,
            )
        }
    }
}
