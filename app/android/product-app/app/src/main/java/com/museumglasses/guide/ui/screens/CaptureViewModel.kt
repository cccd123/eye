package com.museumglasses.guide.ui.screens

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.museumglasses.guide.AppContainer
import com.museumglasses.guide.data.AskOutcome
import com.museumglasses.guide.glasses.CaptureException
import com.museumglasses.guide.glasses.CaptureStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class StepStatus { Pending, Running, Done, Failed }

/** 界面上的一步：眼镜五步 + 恢复网络 + 识别讲解。 */
data class StepUi(val key: String, val label: String, val status: StepStatus = StepStatus.Pending)

sealed interface CapturePhase {
    data object Running : CapturePhase
    data class Failed(val message: String, val canRetryExplain: Boolean) : CapturePhase
    data class Confirm(val guess: String, val guessDisplay: String) : CapturePhase
    data class Message(val text: String) : CapturePhase
    data class Done(val recordId: String) : CapturePhase
}

data class CaptureUi(
    val steps: List<StepUi> = emptyList(),
    val phase: CapturePhase = CapturePhase.Running,
    val photo: File? = null,
    /** 眼镜上的照片删除失败时为 false，界面需提示。 */
    val deletedFromGlasses: Boolean? = null,
)

private const val KEY_NETWORK = "network"
private const val KEY_EXPLAIN = "explain"

class CaptureViewModel(private val app: AppContainer, private val appContext: Context) : ViewModel() {

    private val _ui = MutableStateFlow(CaptureUi())
    val ui: StateFlow<CaptureUi> = _ui.asStateFlow()
    private var job: Job? = null
    private var started = false

    fun startOnce(fromGallery: Boolean, galleryUri: Uri?) {
        if (started) return
        started = true
        if (fromGallery && galleryUri != null) startGallery(galleryUri) else startGlasses()
    }

    fun retry(fromGallery: Boolean, galleryUri: Uri?) {
        val photo = _ui.value.photo
        if (photo != null) explain(photo, _ui.value.deletedFromGlasses)
        else if (fromGallery && galleryUri != null) startGallery(galleryUri)
        else startGlasses()
    }

    /** 重新拍照：丢弃本次照片，从头再走一遍眼镜流程。 */
    fun restartFromGlasses() = startGlasses()

    private fun glassesSteps() = CaptureStep.entries.map { StepUi(it.name, it.label) } +
        StepUi(KEY_NETWORK, "恢复网络") + StepUi(KEY_EXPLAIN, "识别与讲解")

    private fun startGlasses() {
        job?.cancel()
        _ui.value = CaptureUi(steps = glassesSteps())
        job = viewModelScope.launch {
            try {
                val creds = app.settings.hotspotCredentials()
                val captured = app.capture.captureAndFetch(creds, app.history.photoDir) { step ->
                    markRunning(step.name)
                }
                markDone(CaptureStep.Cleanup.name)
                _ui.update { it.copy(photo = captured.file, deletedFromGlasses = captured.deletedFromGlasses) }

                markRunning(KEY_NETWORK)
                if (!app.guide.awaitBackend()) {
                    fail(KEY_NETWORK, "照片已取回，但暂时连不上讲解服务。请确认手机已回到可上网的网络后重试。", canRetryExplain = true)
                    return@launch
                }
                markDone(KEY_NETWORK)
                explainNow(captured.file, captured.deletedFromGlasses)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CaptureException) {
                fail(e.step.name, e.message ?: "眼镜操作失败", canRetryExplain = false)
            } catch (e: Exception) {
                fail(currentRunningKey() ?: KEY_EXPLAIN, e.message ?: "出现错误", canRetryExplain = _ui.value.photo != null)
            }
        }
    }

    private fun startGallery(uri: Uri) {
        job?.cancel()
        _ui.value = CaptureUi(steps = listOf(StepUi(KEY_EXPLAIN, "识别与讲解")))
        job = viewModelScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val out = File(app.history.photoDir, "gallery-${System.currentTimeMillis()}.jpg")
                    appContext.contentResolver.openInputStream(uri)?.use { input ->
                        out.outputStream().use { input.copyTo(it) }
                    } ?: throw IllegalStateException("无法读取这张照片")
                    out
                }
                _ui.update { it.copy(photo = file, deletedFromGlasses = null) }
                explainNow(file, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(KEY_EXPLAIN, e.message ?: "出现错误", canRetryExplain = false)
            }
        }
    }

    /** 已有照片，只重做识别讲解。 */
    private fun explain(photo: File, deleted: Boolean?) {
        job?.cancel()
        job = viewModelScope.launch {
            try {
                explainNow(photo, deleted)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(KEY_EXPLAIN, e.message ?: "讲解服务暂时不可用", canRetryExplain = true)
            }
        }
    }

    private suspend fun explainNow(photo: File, deleted: Boolean?) {
        _ui.update { it.copy(phase = CapturePhase.Running) }
        markRunning(KEY_EXPLAIN)
        handle(app.guide.explainPhoto(photo, deleted))
    }

    /** 游客确认猜测，或从列表里手动选了展品。 */
    fun explainArtifact(name: String) {
        job?.cancel()
        job = viewModelScope.launch {
            try {
                _ui.update { it.copy(phase = CapturePhase.Running) }
                markRunning(KEY_EXPLAIN)
                handle(app.guide.explainArtifact(name, _ui.value.photo, _ui.value.deletedFromGlasses))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(KEY_EXPLAIN, e.message ?: "讲解服务暂时不可用", canRetryExplain = _ui.value.photo != null)
            }
        }
    }

    private fun handle(outcome: AskOutcome) {
        markDone(KEY_EXPLAIN)
        _ui.update {
            it.copy(
                phase = when (outcome) {
                    is AskOutcome.Saved -> CapturePhase.Done(outcome.record.id)
                    is AskOutcome.Uncertain -> CapturePhase.Confirm(outcome.guess, outcome.guessDisplay)
                    is AskOutcome.Message -> CapturePhase.Message(outcome.text)
                },
            )
        }
    }

    private fun currentRunningKey() = _ui.value.steps.firstOrNull { it.status == StepStatus.Running }?.key

    /** 把 key 之前的步骤标为完成、key 标为进行中。 */
    private fun markRunning(key: String) = _ui.update { ui ->
        val idx = ui.steps.indexOfFirst { it.key == key }
        ui.copy(steps = ui.steps.mapIndexed { i, s ->
            when {
                i < idx -> s.copy(status = StepStatus.Done)
                i == idx -> s.copy(status = StepStatus.Running)
                else -> s
            }
        })
    }

    private fun markDone(key: String) = _ui.update { ui ->
        ui.copy(steps = ui.steps.map { if (it.key == key) it.copy(status = StepStatus.Done) else it })
    }

    private fun fail(key: String, message: String, canRetryExplain: Boolean) = _ui.update { ui ->
        ui.copy(
            steps = ui.steps.map { if (it.key == key) it.copy(status = StepStatus.Failed) else it },
            phase = CapturePhase.Failed(message, canRetryExplain),
        )
    }

    override fun onCleared() {
        // 取消时 CaptureSession 的 finally 会在 NonCancellable 中关闭眼镜 Wi-Fi 并释放热点
        job?.cancel()
    }
}
