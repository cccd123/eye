package com.museumglasses.guide.ui.components

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.museumglasses.guide.ui.theme.Palette
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

/**
 * 页面级播放控制：一个页面只有一个播放器，讲解和各条追问共用。
 * 音频交给系统路由（扬声器 / 有线 / 蓝牙耳机）；眼镜端播放待厂家确认后再做。
 */
@Stable
class NarrationController(context: Context) {
    val player: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
            /* handleAudioFocus = */ true,
        )
        setHandleAudioBecomingNoisy(true)   // 拔耳机时自动暂停
    }

    var currentPath by mutableStateOf<String?>(null)
        private set
    var currentTitle by mutableStateOf("")
        private set
    var isPlaying by mutableStateOf(false)
        internal set
    var positionMs by mutableLongStateOf(0L)
        internal set
    var durationMs by mutableLongStateOf(0L)
        internal set
    var speed by mutableFloatStateOf(1f)
        private set

    fun load(path: String, title: String, autoplay: Boolean) {
        if (path == currentPath) {
            if (autoplay) player.play()
            return
        }
        if (!File(path).exists()) return
        currentPath = path
        currentTitle = title
        positionMs = 0
        durationMs = 0
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(File(path))))
        player.prepare()
        player.playWhenReady = autoplay
    }

    fun toggle() {
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
        if (player.isPlaying) player.pause() else player.play()
    }

    fun seekTo(fraction: Float) {
        if (durationMs > 0) player.seekTo((durationMs * fraction).toLong())
    }

    fun cycleSpeed() {
        speed = when (speed) {
            1f -> 1.25f
            1.25f -> 1.5f
            1.5f -> 0.75f
            else -> 1f
        }
        player.setPlaybackSpeed(speed)
    }

    fun release() = player.release()
}

@Composable
fun rememberNarrationController(): NarrationController {
    val context = LocalContext.current
    val controller = remember { NarrationController(context.applicationContext) }
    DisposableEffect(controller) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                controller.isPlaying = isPlaying
            }
        }
        controller.player.addListener(listener)
        onDispose {
            controller.player.removeListener(listener)
            controller.release()
        }
    }
    LaunchedEffect(controller.isPlaying) {
        while (true) {
            controller.positionMs = controller.player.currentPosition.coerceAtLeast(0)
            val d = controller.player.duration
            controller.durationMs = if (d == C.TIME_UNSET) 0 else d.coerceAtLeast(0)
            if (!controller.isPlaying) break
            delay(250)
        }
    }
    return controller
}

/** 底部播放条：播放 / 暂停、进度、时间、倍速。 */
@Composable
fun NarrationBar(controller: NarrationController, modifier: Modifier = Modifier) {
    if (controller.currentPath == null) return
    var dragging by remember { mutableStateOf<Float?>(null) }
    val fraction = dragging ?: if (controller.durationMs > 0)
        (controller.positionMs.toFloat() / controller.durationMs).coerceIn(0f, 1f) else 0f

    Column(
        modifier
            .fillMaxWidth()
            .background(Palette.Paper)
            .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            FilledIconButton(
                onClick = controller::toggle,
                modifier = Modifier.size(44.dp),
                colors = IconButtonDefaults.filledIconButtonColors(
                    containerColor = Palette.Ink, contentColor = Palette.WarmWhite,
                ),
            ) {
                Icon(
                    if (controller.isPlaying) PauseIcon else Icons.Filled.PlayArrow,
                    contentDescription = if (controller.isPlaying) "暂停" else "播放",
                )
            }
            Column(Modifier.weight(1f)) {
                Text(controller.currentTitle, style = MaterialTheme.typography.titleSmall, color = Palette.Ink, maxLines = 1)
                Text(
                    "${fmt(controller.positionMs)} / ${fmt(controller.durationMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Palette.InkFaint,
                )
            }
            TextButton(onClick = controller::cycleSpeed) {
                Text(
                    "${controller.speed}x".replace(".0x", "x"),
                    style = MaterialTheme.typography.labelMedium,
                    color = Palette.Bronze,
                )
            }
        }
        Slider(
            value = fraction,
            onValueChange = { dragging = it },
            onValueChangeFinished = {
                dragging?.let(controller::seekTo)
                dragging = null
            },
            colors = SliderDefaults.colors(
                thumbColor = Palette.Bronze,
                activeTrackColor = Palette.Bronze,
                inactiveTrackColor = Palette.Line,
            ),
        )
    }
}

private fun fmt(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
}
