package com.museumglasses.guide.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class Source { REAL, MOCK, MISSING }

/** 每个展示字段都带来源标记；界面对 MOCK 字段显示"（模拟）"。 */
data class Field<T>(val value: T?, val source: Source) {
    val isMock get() = source == Source.MOCK
    val isPresent get() = value != null && source != Source.MISSING

    companion object {
        fun <T> real(v: T?): Field<T> = if (v == null) missing() else Field(v, Source.REAL)
        fun <T> mock(v: T?): Field<T> = if (v == null) missing() else Field(v, Source.MOCK)
        fun <T> missing(): Field<T> = Field(null, Source.MISSING)
    }
}

data class ExhibitDetail(
    val id: String?,
    val name: Field<String>,
    /** 展品标准图（URL 或资源）。后端暂无此接口，目前为模拟占位。 */
    val image: Field<String>,
    val era: Field<String>,
    val material: Field<String>,
    val intro: Field<String>,
    val narration: Field<String>,
    val audioPath: Field<String>,
    val visitorPhoto: Field<String>,
)

/**
 * 展品资料：真实数据来自后端响应，模拟数据来自 assets/mock/exhibits_mock.json，两者分开存放。
 * 合并规则：真实优先；缺失才取模拟并标记 MOCK；两者都没有则 MISSING（界面不显示）。
 * 后端补上 GET /api/artifacts/{name} 后，只需在这里加一个远程来源，界面代码不变。
 */
class ExhibitRepository(context: Context) {

    @Serializable
    private data class MockEntry(
        val era: String? = null,
        val material: String? = null,
        val intro: String? = null,
        val image: String? = null,
    )

    @Serializable
    private data class MockFile(
        val mock: Boolean = true,
        val default: MockEntry = MockEntry(),
        val items: Map<String, MockEntry> = emptyMap(),
    )

    private val mock: MockFile = runCatching {
        val text = context.assets.open("mock/exhibits_mock.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        Json { ignoreUnknownKeys = true }.decodeFromString(MockFile.serializer(), text)
    }.getOrDefault(MockFile())

    fun detailFor(record: VisitRecord): ExhibitDetail {
        val m = record.artifactName?.let { mock.items[it] } ?: mock.default
        return ExhibitDetail(
            id = record.artifactName,
            name = Field.real(record.artifactDisplay ?: record.artifactName),
            image = Field.mock(m.image ?: mock.default.image),
            era = Field.mock(m.era ?: mock.default.era),
            material = Field.mock(m.material ?: mock.default.material),
            intro = Field.mock(m.intro ?: mock.default.intro),
            narration = Field.real(record.answer.ifBlank { null }),
            audioPath = Field.real(record.audioPath),
            visitorPhoto = Field.real(record.photoPath),
        )
    }
}
