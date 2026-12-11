package it.natale.printerbot

import org.json.JSONObject
import java.io.File

/** Un messaggio da stampare. */
data class PrintJob(
    val id: Long,
    val chatId: Long,
    val messageId: Long,
    val author: String,
    val time: String,
    val text: String?,
    val photoFileId: String?,
    val kind: String = "msg",   // "msg" | "test"
    var attempts: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("chatId", chatId).put("messageId", messageId)
        .put("author", author).put("time", time)
        .put("text", text ?: JSONObject.NULL).put("photo", photoFileId ?: JSONObject.NULL)
        .put("kind", kind).put("attempts", attempts)

    companion object {
        fun fromJson(j: JSONObject) = PrintJob(
            j.getLong("id"), j.getLong("chatId"), j.getLong("messageId"),
            j.getString("author"), j.getString("time"),
            if (j.isNull("text")) null else j.getString("text"),
            if (j.isNull("photo")) null else j.getString("photo"),
            j.optString("kind", "msg"), j.optInt("attempts", 0),
        )
    }
}

/** Coda FIFO salvata su disco: un file JSON per lavoro (+ eventuale foto scaricata). */
class JobQueue(baseDir: File) {
    private val dir = File(baseDir, "queue").apply { mkdirs() }
    private val lock = Object()
    private var nextId: Long

    init {
        nextId = (dir.listFiles()?.mapNotNull { it.name.substringBefore('.').toLongOrNull() }?.maxOrNull() ?: 0L) + 1
    }

    fun photoFile(job: PrintJob) = File(dir, "${job.id}.img")

    fun add(make: (Long) -> PrintJob): PrintJob = synchronized(lock) {
        val job = make(nextId++)
        val tmp = File(dir, "${job.id}.json.tmp")
        tmp.writeText(job.toJson().toString())
        tmp.renameTo(File(dir, "${job.id}.json"))
        lock.notifyAll()
        job
    }

    private fun files() = (dir.listFiles { f -> f.name.endsWith(".json") } ?: emptyArray())
        .sortedBy { it.name.substringBefore('.').toLongOrNull() ?: Long.MAX_VALUE }

    fun peek(): PrintJob? = synchronized(lock) {
        for (f in files()) {
            val j = runCatching { PrintJob.fromJson(JSONObject(f.readText())) }.getOrNull()
            if (j != null) return j
            f.delete() // file corrotto
        }
        null
    }

    fun update(job: PrintJob) = synchronized(lock) {
        File(dir, "${job.id}.json").takeIf { it.exists() }?.writeText(job.toJson().toString())
    }

    fun remove(job: PrintJob) = synchronized(lock) {
        File(dir, "${job.id}.json").delete()
        photoFile(job).delete()
    }

    fun size(): Int = synchronized(lock) { files().size }

    fun clear(): Int = synchronized(lock) {
        val n = files().size
        dir.listFiles()?.forEach { it.delete() }
        n
    }

    /** Attende un nuovo lavoro (o il timeout). */
    fun awaitWork(ms: Long) = synchronized(lock) { lock.wait(ms) }

    fun wake() = synchronized(lock) { lock.notifyAll() }
}
