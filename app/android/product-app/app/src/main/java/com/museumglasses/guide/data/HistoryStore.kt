package com.museumglasses.guide.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

/**
 * "我的参观"本地记录：一个 JSON 文件 + 照片/音频文件，全部在应用私有目录。
 * 不依赖后端的 /api/history（那是所有游客共享的）。
 */
class HistoryStore(context: Context) {

    private val dir = File(context.filesDir, "visits").apply { mkdirs() }
    private val file = File(dir, "history.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val mutex = Mutex()

    private val _records = MutableStateFlow<List<VisitRecord>>(emptyList())
    val records: StateFlow<List<VisitRecord>> = _records.asStateFlow()

    val photoDir: File get() = File(dir, "photos").apply { mkdirs() }
    val audioDir: File get() = File(dir, "audio").apply { mkdirs() }

    suspend fun load() = withContext(Dispatchers.IO) {
        mutex.withLock {
            _records.value = runCatching {
                if (file.exists()) json.decodeFromString(ListSerializer(VisitRecord.serializer()), file.readText())
                else emptyList()
            }.getOrDefault(emptyList())
        }
    }

    fun get(id: String): VisitRecord? = _records.value.firstOrNull { it.id == id }

    suspend fun add(record: VisitRecord) = update { listOf(record) + it.filter { r -> r.id != record.id } }

    suspend fun appendFollowUp(id: String, followUp: FollowUp) = update { list ->
        list.map { if (it.id == id) it.copy(followUps = it.followUps + followUp) else it }
    }

    suspend fun clearAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            dir.deleteRecursively()
            dir.mkdirs()
            _records.value = emptyList()
        }
    }

    private suspend fun update(change: (List<VisitRecord>) -> List<VisitRecord>) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val next = change(_records.value)
            val tmp = File(dir, "history.json.tmp")
            tmp.writeText(json.encodeToString(ListSerializer(VisitRecord.serializer()), next))
            if (!tmp.renameTo(file)) {
                file.delete()
                tmp.renameTo(file)
            }
            _records.value = next
        }
    }
}
