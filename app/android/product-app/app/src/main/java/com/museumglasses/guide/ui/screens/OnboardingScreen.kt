package com.museumglasses.guide.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.museumglasses.guide.container
import com.museumglasses.guide.ui.components.Hairline
import com.museumglasses.guide.ui.components.PrimaryButton
import com.museumglasses.guide.ui.components.QuietButton
import com.museumglasses.guide.ui.components.SectionLabel
import com.museumglasses.guide.ui.components.StatusDot
import com.museumglasses.guide.ui.theme.Palette
import com.museumglasses.guide.ui.util.glassesPermissions
import kotlinx.coroutines.launch

private data class Page(val label: String, val title: String, val body: String)

private val pages = listOf(
    Page("导览", "走到展品前，\n拍一下就能听讲解", "戴上眼镜，在手机上点「拍照讲解」。眼镜拍下展品，讲解文字和语音会出现在手机上。"),
    Page("追问", "想知道更多，\n直接问", "讲解之后可以继续用文字或语音追问，回答会接着这件展品往下讲。"),
    Page("隐私", "照片只用于识别展品", "照片会发送到导览服务器用于识别和讲解。照片取回手机后，会立即从眼镜上删除；手机上的参观记录可以随时在设置里清除。"),
)

@Composable
fun OnboardingScreen(onDone: () -> Unit) {
    val app = container()
    val scope = rememberCoroutineScope()
    var index by remember { mutableIntStateOf(0) }
    val finish: () -> Unit = {
        scope.launch {
            app.settings.setOnboardingDone()
            onDone()
        }
    }
    // 无论用户是否授权都进入首页；未授权时在连接眼镜时会再次说明
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { finish() }

    val page = pages[index]
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 28.dp),
    ) {
        Spacer(Modifier.height(56.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            SectionLabel("${index + 1} / ${pages.size}  ·  ${page.label}")
            Spacer(Modifier.height(20.dp))
            Text(page.title, style = MaterialTheme.typography.displaySmall, color = Palette.Ink)
            Spacer(Modifier.height(24.dp))
            Hairline(Modifier.width(48.dp))
            Spacer(Modifier.height(24.dp))
            Text(page.body, style = MaterialTheme.typography.bodyLarge, color = Palette.InkSoft)
            if (index == pages.lastIndex) {
                Spacer(Modifier.height(24.dp))
                Text(
                    "下一步会请求蓝牙与附近设备权限，用于连接眼镜；不会读取你的位置。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.InkFaint,
                )
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        ) {
            pages.indices.forEach { i -> StatusDot(if (i == index) Palette.Bronze else Palette.Line) }
        }
        Spacer(Modifier.height(16.dp))
        if (index < pages.lastIndex) {
            PrimaryButton("继续", onClick = { index++ }, modifier = Modifier.fillMaxWidth())
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                QuietButton("跳过", onClick = { index = pages.lastIndex }, color = Palette.InkSoft)
            }
        } else {
            PrimaryButton("授权并开始", onClick = { permissionLauncher.launch(glassesPermissions()) }, modifier = Modifier.fillMaxWidth())
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                QuietButton("稍后再说", onClick = finish, color = Palette.InkSoft)
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

