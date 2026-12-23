package com.museumglasses.guide.ui.screens

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import coil.compose.AsyncImage
import com.museumglasses.guide.PICKED_ARTIFACT_KEY
import com.museumglasses.guide.Routes
import com.museumglasses.guide.container
import com.museumglasses.guide.ui.components.GuideTopBar
import com.museumglasses.guide.ui.components.Hairline
import com.museumglasses.guide.ui.components.Notice
import com.museumglasses.guide.ui.components.PrimaryButton
import com.museumglasses.guide.ui.components.QuietButton
import com.museumglasses.guide.ui.components.SecondaryButton
import com.museumglasses.guide.ui.components.SectionLabel
import com.museumglasses.guide.ui.components.StatusDot
import com.museumglasses.guide.ui.theme.Palette

@Composable
fun CaptureScreen(nav: NavController, entry: NavBackStackEntry, fromGallery: Boolean, galleryUri: Uri?) {
    val app = container()
    val context = LocalContext.current
    val vm: CaptureViewModel = viewModel(viewModelStoreOwner = entry) {
        CaptureViewModel(app, context.applicationContext)
    }
    val ui by vm.ui.collectAsState()

    LaunchedEffect(Unit) { vm.startOnce(fromGallery, galleryUri) }

    // 从"选择展品"页返回的结果
    val picked by entry.savedStateHandle.getStateFlow<String?>(PICKED_ARTIFACT_KEY, null).collectAsState()
    LaunchedEffect(picked) {
        picked?.let {
            entry.savedStateHandle[PICKED_ARTIFACT_KEY] = null
            vm.explainArtifact(it)
        }
    }

    // 讲解完成：替换为展品页，返回时直接回首页
    val phase = ui.phase
    LaunchedEffect(phase) {
        if (phase is CapturePhase.Done) {
            nav.navigate(Routes.exhibit(phase.recordId)) {
                popUpTo(Routes.CAPTURE) { inclusive = true }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        GuideTopBar(if (fromGallery) "相册照片讲解" else "拍照讲解", onBack = { nav.popBackStack() })
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp),
        ) {
            ui.photo?.let { photo ->
                AsyncImage(
                    model = photo,
                    contentDescription = "拍到的照片",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f),
                )
                Spacer(Modifier.height(20.dp))
            }

            when (phase) {
                is CapturePhase.Confirm -> ConfirmBlock(
                    guessDisplay = phase.guessDisplay,
                    onYes = { vm.explainArtifact(phase.guess) },
                    onRetake = { vm.retryCapture(fromGallery, galleryUri, nav) },
                    onPick = { nav.navigate(Routes.browse(true)) },
                )
                is CapturePhase.Message -> {
                    Notice("没有认出这件展品", phase.text)
                    Spacer(Modifier.height(16.dp))
                    PrimaryButton(if (fromGallery) "换一张照片" else "重新拍照", onClick = { vm.retryCapture(fromGallery, galleryUri, nav) }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    SecondaryButton("从展品列表选择", onClick = { nav.navigate(Routes.browse(true)) }, modifier = Modifier.fillMaxWidth())
                }
                else -> {
                    SectionLabel(if (fromGallery) "正在讲解" else "正在从眼镜取回照片")
                    Spacer(Modifier.height(12.dp))
                    ui.steps.forEach { StepRow(it) }
                    Spacer(Modifier.height(8.dp))
                    Hairline()
                }
            }

            if (phase is CapturePhase.Failed) {
                Spacer(Modifier.height(20.dp))
                Notice("没有完成", phase.message, isError = true)
                Spacer(Modifier.height(16.dp))
                PrimaryButton(
                    if (phase.canRetryExplain) "重试讲解" else "重试",
                    onClick = { vm.retry(fromGallery, galleryUri) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (ui.photo != null) {
                    Spacer(Modifier.height(8.dp))
                    SecondaryButton("从展品列表选择", onClick = { nav.navigate(Routes.browse(true)) }, modifier = Modifier.fillMaxWidth())
                }
            }

            if (ui.deletedFromGlasses == false) {
                Spacer(Modifier.height(20.dp))
                Text(
                    "提示：这张照片没能从眼镜上删除。可在「设置 › 清空眼镜上的照片」中手动清除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Palette.Error,
                )
            }
            Spacer(Modifier.height(24.dp))
        }
        if (phase is CapturePhase.Running) {
            Box(Modifier.fillMaxWidth().padding(16.dp).windowInsetsPadding(WindowInsets.navigationBars), contentAlignment = Alignment.Center) {
                QuietButton("取消", onClick = { nav.popBackStack() }, color = Palette.InkSoft)
            }
        }
    }
}

/** 重拍：相册来源回首页重新选；眼镜来源重新走一遍。 */
private fun CaptureViewModel.retryCapture(fromGallery: Boolean, galleryUri: Uri?, nav: NavController) {
    if (fromGallery) nav.popBackStack() else restartFromGlasses()
}

@Composable
private fun StepRow(step: StepUi) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.width(20.dp), contentAlignment = Alignment.Center) {
            when (step.status) {
                StepStatus.Running -> CircularProgressIndicator(Modifier.size(16.dp), color = Palette.Bronze, strokeWidth = 1.5.dp)
                StepStatus.Done -> StatusDot(Palette.Ok)
                StepStatus.Failed -> StatusDot(Palette.Error)
                StepStatus.Pending -> StatusDot(Palette.Line)
            }
        }
        Text(
            step.label,
            style = MaterialTheme.typography.bodyLarge,
            color = when (step.status) {
                StepStatus.Pending -> Palette.InkFaint
                StepStatus.Failed -> Palette.Error
                else -> Palette.Ink
            },
        )
    }
}

@Composable
private fun ConfirmBlock(guessDisplay: String, onYes: () -> Unit, onRetake: () -> Unit, onPick: () -> Unit) {
    Column {
        SectionLabel("请确认")
        Spacer(Modifier.height(8.dp))
        Text("这件展品是", style = MaterialTheme.typography.bodyLarge, color = Palette.InkSoft)
        Text(guessDisplay, style = MaterialTheme.typography.headlineMedium, color = Palette.Ink)
        Text("吗？", style = MaterialTheme.typography.bodyLarge, color = Palette.InkSoft)
        Spacer(Modifier.height(20.dp))
        PrimaryButton("是这件", onClick = onYes, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SecondaryButton("重新拍照", onClick = onRetake, modifier = Modifier.weight(1f))
            SecondaryButton("从列表选择", onClick = onPick, modifier = Modifier.weight(1f))
        }
    }
}
