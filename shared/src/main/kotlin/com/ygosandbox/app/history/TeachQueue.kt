package com.ygosandbox.app.history

import com.ygosandbox.app.platform.AppPlatform
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * The Teach queue: positions the nightly runs picked for Filippo to answer (engine/src/teach.h,
 * tools/ml/teach.py), downloaded from ml-data ([LearningShare.teachQueue]), and his answers. Each
 * answer is kept here (so it's never asked again) and waits in a pending file until it's uploaded
 * ([LearningShare.sendTeachAnswers]); the next nightly run trains on it.
 */
object TeachQueue {
    /** One position to answer. [replay] is the game's replay; the position is after its first [to] steps. */
    data class Item(
        val id: String,
        val src: String,
        val player: Int,
        val turn: Int,
        val phase: String,
        val type: String,
        val labels: List<String>,
        val means: List<Double>,
        val pick: String,
        val human: String?,
        val decks: List<String>,
        val recent: List<String>,
        val to: Int,
        val replay: String,
    )

    data class Answer(val id: String, val label: String?, val also: List<String>, val note: String, val skip: Boolean, val t: Long)

    /** What each source of positions means, in words. */
    fun sourceText(src: String): String = when (src) {
        "close" -> "The engine can't decide between its two best answers"
        "regret" -> "The engine's rating dropped soon after this move"
        "second" -> "Going second: the first play of turn 2"
        "handtrap" -> "A hand trap could be used, Set or summoned"
        "human" -> "A real player chose differently from the engine"
        else -> src
    }

    private val dir get() = File(AppPlatform.current.filesDir, "teach").also { it.mkdirs() }
    val cacheFile get() = File(dir, "review-queue.json.gz")
    private val answersFile get() = File(dir, "answers.jsonl")
    private val pendingFile get() = File(dir, "pending.jsonl")

    @Volatile private var items: List<Item> = emptyList()
    @Volatile private var answeredRemote: Set<String> = emptySet()

    /** Reads the downloaded queue (null file: keeps what's loaded). */
    suspend fun load(file: File?): Unit = withContext(Dispatchers.IO) {
        if (file == null || !file.isFile) return@withContext
        val o = runCatching { JSONObject(GZIPInputStream(file.inputStream()).bufferedReader().use { it.readText() }) }.getOrNull() ?: return@withContext
        val games = o.optJSONObject("games") ?: JSONObject()
        val arr = o.optJSONArray("items") ?: return@withContext
        val out = ArrayList<Item>()
        val remote = HashSet<String>()
        for (i in 0 until arr.length()) {
            val x = arr.getJSONObject(i)
            val id = x.optString("id")
            if (x.optBoolean("answered")) remote += id
            val replay = games.optJSONObject(x.optString("g"))?.toString() ?: continue
            fun strings(k: String) = x.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
            out += Item(
                id = id, src = x.optString("src"), player = x.optInt("p"), turn = x.optInt("turn"), phase = x.optString("phase"),
                type = x.optString("type"), labels = strings("labels"),
                means = x.optJSONArray("means")?.let { a -> (0 until a.length()).map { a.optDouble(it, -1.0) } } ?: emptyList(),
                pick = x.optString("pick"), human = x.optString("human").ifEmpty { null }, decks = strings("decks"),
                recent = strings("recent"), to = x.optInt("to"), replay = replay,
            )
        }
        items = out
        answeredRemote = remote
    }

    private fun lines(f: File): List<String> = runCatching { f.readLines().filter { it.isNotBlank() } }.getOrDefault(emptyList())

    /** Ids answered (or skipped) on this device, and the ones the queue already says are answered. */
    fun answered(): Set<String> = lines(answersFile).mapNotNull { runCatching { JSONObject(it).optString("id") }.getOrNull() }.toSet() + answeredRemote

    /** The positions waiting, newest first as the queue lists them. */
    fun waiting(): List<Item> {
        val done = answered()
        return items.filter { it.id !in done }
    }

    fun answeredCount(): Int = lines(answersFile).size

    fun pendingCount(): Int = lines(pendingFile).size

    /** Saves an answer here and in the pending file (uploaded by [upload]). */
    suspend fun answer(a: Answer): Unit = withContext(Dispatchers.IO) {
        val o = JSONObject().put("id", a.id).put("t", a.t)
        if (a.skip || a.label == null) o.put("skip", true) else o.put("label", a.label)
        if (a.also.isNotEmpty()) o.put("also", org.json.JSONArray(a.also))
        if (a.note.isNotBlank()) o.put("note", a.note.trim())
        val line = o.toString() + "\n"
        synchronized(this@TeachQueue) {
            answersFile.appendText(line)
            pendingFile.appendText(line)
        }
    }

    /** Uploads the pending answers; returns how many went. Throws when the upload fails (they stay pending). */
    suspend fun upload(): Int {
        val todo = synchronized(this) { lines(pendingFile) }
        if (todo.isEmpty()) return 0
        LearningShare.sendTeachAnswers(todo)
        synchronized(this) {
            // answers given while uploading stay pending
            val now = lines(pendingFile)
            val rest = now.drop(todo.size)
            pendingFile.writeText(if (rest.isEmpty()) "" else rest.joinToString("\n") + "\n")
        }
        return todo.size
    }
}
