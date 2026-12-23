package com.museumglasses.guide.data

import kotlinx.coroutines.delay
import java.io.File
import java.util.UUID

sealed interface AskOutcome {
    data class Saved(val record: VisitRecord) : AskOutcome
    /** status = uncertain：请游客确认"是不是这件"。 */
    data class Uncertain(val guess: String, val guessDisplay: String, val photo: File?, val deleted: Boolean?) : AskOutcome
    /** not_recognized / no_artifact / no_speech：显示后端给的提示文字。 */
    data class Message(val text: String, val photo: File?, val deleted: Boolean?) : AskOutcome
}

/** 把"后端讲解 + 下载音频 + 写入本地记录"串起来。 */
class GuideService(
    private val backend: BackendClient,
    private val settings: SettingsStore,
    private val history: HistoryStore,
) {

    /**
     * 释放眼镜热点后等待后端可达。实测手机约 6.1 s 回落到原 Wi-Fi 并通过联网验证；
     * 本地演示模式下后端在局域网里，可能没有"联网验证"，所以直接以 /api/health 是否可达为准。
     */
    suspend fun awaitBackend(timeoutMs: Long = 25_000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (backend.isReachable()) return true
            delay(1000)
        }
        return false
    }

    suspend fun explainPhoto(photo: File, deletedFromGlasses: Boolean?): AskOutcome {
        val s = settings.current()
        val r = backend.ask(deviceId = s.sessionId, persona = s.persona, image = photo)
        return when {
            r.isOk -> AskOutcome.Saved(save(r, photo, deletedFromGlasses))
            r.isUncertain && r.guess != null ->
                AskOutcome.Uncertain(r.guess, r.guessDisplay ?: r.guess, photo, deletedFromGlasses)
            else -> AskOutcome.Message(r.answer, photo, deletedFromGlasses)
        }
    }

    /** 游客确认了猜测，或从列表里手动选择了展品。 */
    suspend fun explainArtifact(artifactName: String, photo: File?, deletedFromGlasses: Boolean?): AskOutcome {
        val s = settings.current()
        val r = backend.ask(deviceId = s.sessionId, persona = s.persona, artifactName = artifactName)
        return if (r.isOk) AskOutcome.Saved(save(r, photo, deletedFromGlasses))
        else AskOutcome.Message(r.answer, photo, deletedFromGlasses)
    }

    /** 追问：文字或手机录音（二选一）。后端按 session_id 沿用上次展品和最近 2 轮对话。 */
    suspend fun followUp(recordId: String, question: String?, audio: File?): FollowUp {
        val s = settings.current()
        val record = history.get(recordId)
        val r = backend.ask(
            deviceId = s.sessionId, persona = s.persona,
            question = question, audio = audio,
            artifactName = record?.artifactName,
        )
        val audioPath = r.audioUrl?.let { fetchAudio(it, "f-" + UUID.randomUUID().toString().take(8)) }
        val f = FollowUp(question = r.question?.ifBlank { null } ?: question.orEmpty(), answer = r.answer, audioPath = audioPath)
        history.appendFollowUp(recordId, f)
        return f
    }

    private suspend fun save(r: AskResponse, photo: File?, deleted: Boolean?): VisitRecord {
        val id = UUID.randomUUID().toString().take(12)
        val audioPath = r.audioUrl?.let { fetchAudio(it, id) }
        val record = VisitRecord(
            id = id,
            createdAt = System.currentTimeMillis(),
            artifactName = r.artifactName,
            artifactDisplay = r.artifactDisplay,
            answer = r.answer,
            audioPath = audioPath,
            photoPath = photo?.absolutePath,
            personaZh = r.persona?.let { Persona(it, r.personaZh ?: it).displayName } ?: r.personaZh,
            glassesPhotoDeleted = deleted,
        )
        history.add(record)
        return record
    }

    private suspend fun fetchAudio(url: String, id: String): String? =
        runCatching { backend.download(url, File(history.audioDir, "$id.mp3")).absolutePath }.getOrNull()
}
