package com.museumglasses.guide.data

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** POST /api/ask 的响应。字段与 server/main.py（v2.2.0）一致；confidence 可能为 null。 */
@Serializable
data class AskResponse(
    val id: String = "",
    val time: String = "",
    val status: String = "",
    @SerialName("artifact_name") val artifactName: String? = null,
    @SerialName("artifact_display") val artifactDisplay: String? = null,
    val guess: String? = null,
    @SerialName("guess_display") val guessDisplay: String? = null,
    val confidence: Double? = null,
    val question: String? = null,
    val answer: String = "",
    val persona: String? = null,
    @SerialName("persona_zh") val personaZh: String? = null,
    @SerialName("audio_url") val audioUrl: String? = null,
    @SerialName("image_url") val imageUrl: String? = null,
) {
    val isOk get() = status == "ok"
    val isUncertain get() = status == "uncertain"
}

@Serializable
data class ArtifactItem(
    val name: String,
    @SerialName("has_image") val hasImage: Boolean = false,
    /** 仅 gateway 模式返回；local 模式缺省。 */
    @SerialName("has_text") val hasText: Boolean? = null,
    val display: String = name,
)

@Serializable
data class Persona(
    val key: String,
    @SerialName("name_zh") val nameZh: String,
    @SerialName("name_en") val nameEn: String = key,
) {
    /** 面向游客的名称。后端的"社畜"不适合直接展示。 */
    val displayName: String
        get() = when (key) {
            "worker" -> "简明版"
            "expert" -> "专家讲解"
            "child" -> "儿童版"
            "student" -> "大学生版"
            "teacher" -> "老师讲解"
            "archaeologist" -> "考古视角"
            else -> nameZh
        }
}

@Serializable
data class Health(
    val status: String = "",
    val mock: Boolean = false,
)

/** 一次参观中讲过的一件展品（只存本机）。 */
@Serializable
data class VisitRecord(
    val id: String,
    val createdAt: Long,
    val artifactName: String?,
    val artifactDisplay: String?,
    val answer: String,
    val audioPath: String?,
    val photoPath: String?,
    val personaZh: String?,
    val followUps: List<FollowUp> = emptyList(),
    /** 眼镜上的原照片是否已删除；null 表示不是来自眼镜。 */
    val glassesPhotoDeleted: Boolean? = null,
)

@Serializable
data class FollowUp(
    val question: String,
    val answer: String,
    val audioPath: String?,
)
