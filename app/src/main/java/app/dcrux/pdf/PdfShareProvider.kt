package app.dcrux.pdf

import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import app.dcrux.data.AppJson
import app.dcrux.data.MainsAnswer
import app.dcrux.data.SavedQuestionSet
import app.dcrux.data.TestResult
import app.dcrux.graph
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Hands a test-result PDF to another app as a stream. The PDF is generated at the moment
 * the receiving app reads it and written straight into a pipe; there is no file.
 * The provider is not exported: an app can read only the one URI it was explicitly shared.
 */
class PdfShareProvider : ContentProvider() {
    override fun onCreate() = true

    private fun idOf(uri: Uri): Long = uri.pathSegments.getOrNull(1)?.toLongOrNull() ?: throw FileNotFoundException("Unknown document")

    private fun load(uri: Uri): TestResult {
        if (uri.pathSegments.firstOrNull() == "saved") {
            val key = uri.pathSegments.getOrNull(1).orEmpty()
            return savedCache[key] ?: throw FileNotFoundException("Question set expired")
        }
        val id = idOf(uri)
        val g = context!!.graph
        val record = runBlocking { g.db.tests().get(id) } ?: throw FileNotFoundException("No such result")
        val json = g.secure.decrypt(record.payload) ?: throw FileNotFoundException("Result cannot be read on this device")
        return AppJson.decodeFromString(json)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val result = load(uri)
        val pipe = ParcelFileDescriptor.createPipe()
        val ctx = context!!.applicationContext
        thread(name = "dcrux-pdf") {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { ResultPdf.write(ctx, result, it) } }
        }
        return pipe[0]
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(cols, 1).apply {
            addRow(cols.map { if (it == OpenableColumns.DISPLAY_NAME) uri.lastPathSegment ?: "DCrux-test.pdf" else null })
        }
    }

    override fun getType(uri: Uri): String = "application/pdf"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        private val savedCache = ConcurrentHashMap<String, TestResult>()

        fun share(context: Context, id: Long) {
            val uri = Uri.parse("content://app.dcrux.pdf/test/$id/DCrux-test-$id.pdf")
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("DCrux test result", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "Share result as PDF").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }

        fun shareQuestions(context: Context, set: SavedQuestionSet) {
            if (savedCache.size > 30) savedCache.clear()
            val asResult = TestResult(
                title = set.title,
                exam = set.exam,
                difficulty = set.difficulty,
                dayKey = set.dayKey,
                questions = if (set.isMains) emptyList() else set.questions,
                answers = emptyList(),
                correct = 0,
                total = if (set.isMains) set.mains.size else set.questions.size,
                stars = 0,
                durationSec = 0,
                takenAt = set.savedAt,
                kind = set.kind,
                mains = if (set.isMains) set.mains.map { MainsAnswer(it) } else emptyList(),
                attempts = 0, // marks questions-only PDF
            )
            savedCache[set.id] = asResult
            val safe = set.title.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-').take(40).ifEmpty { "questions" }
            val uri = Uri.parse("content://app.dcrux.pdf/saved/${set.id}/DCrux-$safe.pdf")
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/pdf"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("DCrux question set", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(send, "Export questions as PDF").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }
    }
}
