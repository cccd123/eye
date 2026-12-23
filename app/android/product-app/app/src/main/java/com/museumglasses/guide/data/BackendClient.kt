package com.museumglasses.guide.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class BackendException(val code: Int, message: String) : IOException(message)

/**
 * 电脑 FastAPI 后端客户端。只使用产品需要的接口：
 * /api/health、/api/personas、/api/artifacts、/api/ask，以及静态 /audio/。
 * 不使用 /api/history、/ws（全局共享，无用户隔离）。
 *
 * 没有做进程级网络绑定，所以请求总是走系统默认网络。
 */
class BackendClient(private val baseUrl: () -> String) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)      // gateway 模式整体上限 80 s
        .writeTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    private val quick = http.newBuilder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    private fun url(path: String): String = baseUrl().trimEnd('/') + path

    suspend fun health(): Health = get(quick, "/api/health") { json.decodeFromString(Health.serializer(), it) }

    /** 释放眼镜热点后用来判断"网络已恢复、后端可达"。 */
    suspend fun isReachable(): Boolean = runCatching { health().status == "ok" }.getOrDefault(false)

    suspend fun personas(): List<Persona> =
        get(http, "/api/personas") { json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(Persona.serializer()), it) }

    suspend fun artifacts(): List<ArtifactItem> =
        get(http, "/api/artifacts") { json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(ArtifactItem.serializer()), it) }

    /**
     * POST /api/ask（multipart）。
     * @param deviceId 本次参观的 session_id：后端按它隔离追问上下文和"上次展品"
     */
    suspend fun ask(
        deviceId: String,
        persona: String,
        image: File? = null,
        audio: File? = null,
        question: String? = null,
        artifactName: String? = null,
    ): AskResponse = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            addFormDataPart("device_id", deviceId)
            addFormDataPart("source", "app")
            addFormDataPart("audio_format", "mp3")
            addFormDataPart("persona", persona)
            if (!question.isNullOrBlank()) addFormDataPart("question", question.take(800))
            if (!artifactName.isNullOrBlank()) addFormDataPart("artifact_name", artifactName)
            if (image != null) addFormDataPart("image", image.name, image.asRequestBody("image/jpeg".toMediaType()))
            if (audio != null) addFormDataPart("audio", audio.name, audio.asRequestBody("audio/mp4".toMediaType()))
        }.build()
        val request = Request.Builder().url(url("/api/ask")).post(body).build()

        // 503 + Retry-After：gateway 模式模型通道忙，按提示退避后重试一次；504 不自动重放
        repeat(2) { attempt ->
            http.newCall(request).execute().use { resp ->
                if (resp.code == 503 && attempt == 0) {
                    val wait = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 10) ?: 3
                    delay(wait * 1000)
                    return@repeat
                }
                val text = checkOk(resp)
                return@withContext json.decodeFromString(AskResponse.serializer(), text)
            }
        }
        throw BackendException(503, "讲解服务正忙，请稍后再试")
    }

    /** 把 /audio/xxx.mp3 下载到本地。服务器只保留最近 200 个音频，必须拿到响应就下载。 */
    suspend fun download(relativeUrl: String, dest: File): File = withContext(Dispatchers.IO) {
        val target = if (relativeUrl.startsWith("http")) relativeUrl else url(relativeUrl)
        http.newCall(Request.Builder().url(target).build()).execute().use { resp ->
            if (!resp.isSuccessful) throw BackendException(resp.code, "音频下载失败（HTTP ${resp.code}）")
            val tmp = File(dest.parentFile, dest.name + ".part")
            resp.body?.byteStream()?.use { input -> tmp.outputStream().use { input.copyTo(it) } }
                ?: throw IOException("音频为空")
            if (!tmp.renameTo(dest)) throw IOException("音频保存失败")
            dest
        }
    }

    private suspend fun <T> get(client: OkHttpClient, path: String, parse: (String) -> T): T =
        withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).build()).execute().use { parse(checkOk(it)) }
        }

    private fun checkOk(resp: Response): String {
        val text = resp.body?.string().orEmpty()
        if (resp.isSuccessful) return text
        throw BackendException(resp.code, friendlyError(resp.code, text))
    }

    /** 后端错误体为 {"detail": "..."}；表单校验失败时 detail 是数组。 */
    private fun friendlyError(code: Int, body: String): String {
        val detail = runCatching {
            when (val d = json.parseToJsonElement(body).jsonObject["detail"]) {
                is JsonPrimitive -> d.content
                is JsonArray -> "请求参数有误"
                is JsonObject -> d.toString()
                else -> null
            }
        }.getOrNull()
        return when (code) {
            413 -> "照片或录音太大"
            422 -> detail ?: "照片或录音无法识别"
            503 -> detail ?: "讲解服务正忙，请稍后再试"
            502, 504 -> detail ?: "讲解服务暂时不可用，请稍后再试"
            else -> detail ?: "服务器返回错误（HTTP $code）"
        }
    }
}
