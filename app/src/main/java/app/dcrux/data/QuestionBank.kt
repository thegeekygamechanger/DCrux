package app.dcrux.data

import app.dcrux.Graph
import app.dcrux.mains.MainsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.UUID

/**
 * Portable saved question set (Prelims or Mains), independent of whether it was attempted.
 * Stored encrypted on the device and exportable/importable as plain JSON.
 */
@Serializable
data class SavedQuestionSet(
    val id: String = UUID.randomUUID().toString(),
    val version: Int = 1,
    val kind: String = "prelims", // "prelims" or "mains"
    val title: String,
    val exam: String,
    val difficulty: String,
    val dayKey: String,
    val attempted: Boolean = false,
    val questions: List<QuizQuestion> = emptyList(),
    val mains: List<MainsQuestion> = emptyList(),
    val savedAt: Long = System.currentTimeMillis(),
) {
    val isMains: Boolean get() = kind == "mains"
    val count: Int get() = if (isMains) mains.size else questions.size
    fun stems(): List<String> = if (isMains) mains.map { it.q } else questions.map { it.q }
}

object QuestionBank {
    private fun file(g: Graph): File = File(g.platform.filesDir, "saved_questions")
    private fun signature(set: SavedQuestionSet): String =
        set.kind + "|" + set.stems().map { it.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim() }.sorted().joinToString("||")

    fun loadSync(g: Graph): List<SavedQuestionSet> = runCatching {
        val f = file(g)
        if (!f.exists()) return emptyList()
        val raw = g.secure.decrypt(f.readText()) ?: return emptyList()
        AppJson.decodeFromString<List<SavedQuestionSet>>(raw).sortedByDescending { it.savedAt }
    }.getOrDefault(emptyList())

    private fun writeSync(g: Graph, list: List<SavedQuestionSet>) {
        val f = file(g)
        f.parentFile?.mkdirs()
        f.writeText(g.secure.encrypt(AppJson.encodeToString(list)))
    }

    suspend fun load(g: Graph): List<SavedQuestionSet> = withContext(Dispatchers.IO) { loadSync(g) }

    suspend fun save(g: Graph, set: SavedQuestionSet): Pair<List<SavedQuestionSet>, Boolean> = withContext(Dispatchers.IO) {
        val cur = loadSync(g).toMutableList()
        val sig = signature(set)
        val idx = cur.indexOfFirst { signature(it) == sig }
        val updated: Boolean
        if (idx >= 0) {
            val prev = cur[idx]
            cur[idx] = prev.copy(attempted = prev.attempted || set.attempted, savedAt = System.currentTimeMillis())
            updated = true
        } else {
            cur.add(0, set.copy(savedAt = System.currentTimeMillis()))
            updated = false
        }
        val sorted = cur.sortedByDescending { it.savedAt }
        writeSync(g, sorted)
        sorted to updated
    }

    suspend fun delete(g: Graph, id: String): List<SavedQuestionSet> = withContext(Dispatchers.IO) {
        val next = loadSync(g).filterNot { it.id == id }
        writeSync(g, next)
        next
    }

    fun fromResult(r: TestResult): SavedQuestionSet = SavedQuestionSet(
        kind = if (r.isMains) "mains" else "prelims",
        title = r.title,
        exam = r.exam,
        difficulty = r.difficulty,
        dayKey = r.dayKey,
        attempted = true,
        questions = if (r.isMains) emptyList() else r.questions,
        mains = if (r.isMains) r.mains.map { it.question } else emptyList(),
    )

    fun exportJson(set: SavedQuestionSet): String = AppJson.encodeToString(set.copy(savedAt = System.currentTimeMillis()))

    fun parseJson(raw: String): SavedQuestionSet {
        val text = raw.trim()
        if (text.isEmpty()) throw IllegalArgumentException("Paste a saved question-set JSON first.")
        // Accept either SavedQuestionSet JSON or raw TestResult JSON.
        val parsed = runCatching { AppJson.decodeFromString<SavedQuestionSet>(text) }.getOrNull()
        val set = if (parsed != null && (parsed.questions.isNotEmpty() || parsed.mains.isNotEmpty())) {
            parsed.copy(id = UUID.randomUUID().toString(), savedAt = System.currentTimeMillis())
        } else {
            val res = runCatching { AppJson.decodeFromString<TestResult>(text) }.getOrNull()
                ?: throw IllegalArgumentException("Invalid question-set JSON.")
            fromResult(res).copy(attempted = false)
        }
        if (set.isMains) {
            val valid = set.mains.filter { it.q.isNotBlank() }
            if (valid.isEmpty()) throw IllegalArgumentException("No valid Mains questions found.")
            return set.copy(mains = valid)
        } else {
            val valid = set.questions.filter { it.q.isNotBlank() && it.options.size >= 2 && it.answer in it.options.indices }
            if (valid.isEmpty()) throw IllegalArgumentException("No valid Prelims questions found.")
            return set.copy(questions = valid)
        }
    }

    suspend fun allStems(g: Graph, mains: Boolean, limit: Int = 100): List<String> = withContext(Dispatchers.Default) {
        val fromTests = g.db.tests().all()
            .sortedByDescending { it.createdAt }
            .mapNotNull { MainsStore.decode(g, it) }
            .filter { it.isMains == mains }
            .flatMap { r -> if (mains) r.mains.map { it.question.q } else r.questions.map { it.q } }
        val fromSaved = loadSync(g)
            .filter { it.isMains == mains }
            .flatMap { it.stems() }
        (fromTests + fromSaved).map { it.trim() }.filter { it.isNotBlank() }.distinct().take(limit)
    }
}
