package com.museumglasses.guide.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import coil.compose.AsyncImage
import com.museumglasses.guide.AppContainer
import com.museumglasses.guide.container
import com.museumglasses.guide.data.FollowUp
import com.museumglasses.guide.ui.components.CenteredHint
import com.museumglasses.guide.ui.components.GuideTopBar
import com.museumglasses.guide.ui.components.Hairline
import com.museumglasses.guide.ui.components.MetaItem
import com.museumglasses.guide.ui.components.MockTag
import com.museumglasses.guide.ui.components.NarrationBar
import com.museumglasses.guide.ui.components.PlaceholderArtwork
import com.museumglasses.guide.ui.components.QuietButton
import com.museumglasses.guide.ui.components.SectionLabel
import com.museumglasses.guide.ui.components.rememberNarrationController
import com.museumglasses.guide.ui.theme.Palette
import com.museumglasses.guide.ui.util.PhoneRecorder
import com.museumglasses.guide.ui.util.hasMicPermission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

class ExhibitViewModel(private val app: AppContainer, private val recordId: String) : ViewModel() {
    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()
    private val _lastAnswerAudio = MutableStateFlow<String?>(null)
    val lastAnswerAudio: StateFlow<String?> = _lastAnswerAudio.asStateFlow()

    fun ask(question: String?, audio: File?) {
        if (_sending.value) return
        if (question.isNullOrBlank() && audio == null) return
        viewModelScope.launch {
            _sending.value = true
            _error.value = null
            try {
                val f = app.guide.followUp(recordId, question?.trim(), audio)
                _lastAnswerAudio.value = f.audioPath
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _error.value = e.message ?: "没有得到回答，请稍后再试"
            } finally {
                audio?.delete()
                _sending.value = false
            }
        }
    }
}

@Composable
fun ExhibitScreen(id: String, onBack: () -> Unit) {
    val app = container()
    val context = LocalContext.current
    val records by app.history.records.collectAsState()
    val record = records.firstOrNull { it.id == id }
    val vm: ExhibitViewModel = viewModel(key = "exhibit-$id") { ExhibitViewModel(app, id) }
    val sending by vm.sending.collectAsState()
    val error by vm.error.collectAsState()
    val lastAnswerAudio by vm.lastAnswerAudio.collectAsState()
    val player = rememberNarrationController()
    val listState = rememberLazyListState()

    if (record == null) {
        Column(Modifier.fillMaxSize()) {
            GuideTopBar(onBack = onBack)
            CenteredHint("这条记录已被清除。")
        }
        return
    }
    val detail = remember(record) { app.exhibits.detailFor(record) }

    // 刚完成的讲解自动播放；从记录里打开的不自动播放
    LaunchedEffect(record.audioPath) {
        record.audioPath?.let {
            player.load(it, "讲解", autoplay = System.currentTimeMillis() - record.createdAt < 120_000)
        }
    }
    // 新追问的回答：自动播放并滚到底部
    LaunchedEffect(lastAnswerAudio) {
        lastAnswerAudio?.let { player.load(it, "追问 ${record.followUps.size}", autoplay = true) }
        if (record.followUps.isNotEmpty()) listState.animateScrollToItem(listState.layoutInfo.totalItemsCount.coerceAtLeast(1) - 1)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        GuideTopBar(onBack = onBack)
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            item {
                val photoPath = detail.visitorPhoto.value
                if (photoPath != null) {
                    AsyncImage(
                        model = File(photoPath),
                        contentDescription = "您拍摄的展品照片",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().aspectRatio(4f / 3f).background(Palette.Paper),
                    )
                    Text(
                        "您的拍摄",
                        modifier = Modifier.padding(start = 24.dp, top = 8.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = Palette.InkFaint,
                    )
                } else {
                    PlaceholderArtwork()
                }
            }
            item {
                Column(Modifier.padding(horizontal = 24.dp, vertical = 20.dp)) {
                    Text(
                        detail.name.value ?: "未命名展品",
                        style = MaterialTheme.typography.headlineMedium,
                        color = Palette.Ink,
                    )
                    Spacer(Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                        if (detail.era.isPresent) MetaItem("年代", detail.era.value!!, detail.era.isMock)
                        if (detail.material.isPresent) MetaItem("材质", detail.material.value!!, detail.material.isMock)
                    }
                    Spacer(Modifier.height(20.dp))
                    Hairline()
                }
            }
            item {
                Column(Modifier.padding(horizontal = 24.dp)) {
                    SectionLabel("讲解" + (record.personaZh?.let { " · $it" } ?: ""))
                    Spacer(Modifier.height(10.dp))
                    Text(detail.narration.value ?: "", style = MaterialTheme.typography.bodyLarge, color = Palette.Ink)
                    if (record.audioPath == null) {
                        Text("本条讲解没有语音。", style = MaterialTheme.typography.bodySmall, color = Palette.InkFaint)
                    }
                    Spacer(Modifier.height(28.dp))
                }
            }
            if (detail.intro.isPresent) {
                item {
                    Column(Modifier.padding(horizontal = 24.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SectionLabel("展品介绍")
                            if (detail.intro.isMock) MockTag()
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            detail.intro.value!!,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (detail.intro.isMock) Palette.InkSoft else Palette.Ink,
                        )
                        Spacer(Modifier.height(28.dp))
                    }
                }
            }
            if (record.followUps.isNotEmpty()) {
                item {
                    Column(Modifier.padding(horizontal = 24.dp)) {
                        Hairline()
                        Spacer(Modifier.height(20.dp))
                        SectionLabel("追问")
                    }
                }
                itemsIndexed(record.followUps) { i, f -> FollowUpBlock(i + 1, f) { p -> player.load(p, "追问 ${i + 1}", autoplay = true) } }
            }
            if (sending) item { CenteredHint("正在回答…") }
            error?.let { msg ->
                item {
                    Text(
                        msg,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.Error,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
        NarrationBar(player)
        FollowUpInput(
            enabled = !sending,
            onSend = { q -> vm.ask(q, null) },
            onVoice = { f -> vm.ask(null, f) },
            micGranted = context.hasMicPermission(),
        )
    }
}

@Composable
private fun FollowUpBlock(n: Int, f: FollowUp, onPlay: (String) -> Unit) {
    Column(Modifier.padding(horizontal = 24.dp, vertical = 14.dp)) {
        Text("问 $n", style = MaterialTheme.typography.labelSmall, color = Palette.InkFaint)
        Text(f.question.ifBlank { "（语音提问）" }, style = MaterialTheme.typography.titleMedium, color = Palette.Ink)
        Spacer(Modifier.height(8.dp))
        Text(f.answer, style = MaterialTheme.typography.bodyLarge, color = Palette.Ink)
        f.audioPath?.let { p -> QuietButton("播放这段回答", onClick = { onPlay(p) }) }
    }
}

@Composable
private fun FollowUpInput(
    enabled: Boolean,
    onSend: (String) -> Unit,
    onVoice: (File) -> Unit,
    micGranted: Boolean,
) {
    val context = LocalContext.current
    var text by remember { mutableStateOf("") }
    var recording by remember { mutableStateOf(false) }
    var micAllowed by remember { mutableStateOf(micGranted) }
    val recorder = remember { PhoneRecorder(context.applicationContext) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { micAllowed = it }

    Column(
        Modifier
            .fillMaxWidth()
            .background(Palette.WarmWhite)
            .windowInsetsPadding(WindowInsets.navigationBars)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Hairline()
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(800) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                placeholder = { Text("继续追问这件展品", style = MaterialTheme.typography.bodyMedium) },
                textStyle = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                enabled = enabled,
                shape = MaterialTheme.shapes.small,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Palette.Bronze,
                    unfocusedBorderColor = Palette.Line,
                    cursorColor = Palette.Bronze,
                ),
            )
            QuietButton("发送", onClick = {
                if (enabled && text.isNotBlank()) {
                    onSend(text)
                    text = ""
                }
            })
        }
        Spacer(Modifier.height(8.dp))
        // 按住说话：按下开始录音，松开发送
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .border(1.dp, if (recording) Palette.Bronze else Palette.Line, MaterialTheme.shapes.small)
                .background(if (recording) Palette.Paper else Palette.WarmWhite)
                .pointerInput(enabled, micAllowed) {
                    detectTapGestures(onPress = {
                        if (!enabled) return@detectTapGestures
                        if (!micAllowed) {
                            micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            return@detectTapGestures
                        }
                        recording = recorder.start()
                        val released = tryAwaitRelease()
                        if (recording) {
                            recording = false
                            val file = recorder.stop()
                            if (released && file != null) onVoice(file) else file?.delete()
                        }
                    })
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (recording) "松开发送" else "按住说话",
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) Palette.Ink else Palette.InkFaint,
            )
        }
    }
}
