package io.github.yzquierdo17.recall

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Recording(
    val audio: File,
    val number: String,
    val name: String?,
    val incoming: Boolean,
    val startedAt: Long,
    val durationMs: Long,
    val starred: Boolean = false,
    val note: String = "",
) {
    val title: String get() = name ?: number.ifBlank { "Unknown number" }
    val transcriptFile: File get() = File(audio.parentFile, audio.nameWithoutExtension + ".txt")
    fun transcript(): String? = transcriptFile.takeIf { it.exists() }?.readText()
}

/** Recordings live in the app's own storage: Android/data/<package>/files/recordings. */
object RecordingStore {

    fun dir(ctx: Context): File =
        File(ctx.getExternalFilesDir(null), "recordings").apply { mkdirs() }

    fun newFile(ctx: Context, number: String, incoming: Boolean, startedAt: Long): File {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startedAt))
        val safeNumber = number.filter { it.isDigit() || it == '+' }.ifBlank { "unknown" }
        val dir = if (incoming) "in" else "out"
        return File(dir(ctx), "${stamp}_${dir}_$safeNumber.m4a")
    }

    fun writeMeta(rec: Recording) {
        val json = JSONObject()
            .put("number", rec.number)
            .put("name", rec.name ?: JSONObject.NULL)
            .put("incoming", rec.incoming)
            .put("startedAt", rec.startedAt)
            .put("durationMs", rec.durationMs)
            .put("starred", rec.starred)
            .put("note", rec.note)
        metaFile(rec.audio).writeText(json.toString())
    }

    fun list(ctx: Context): List<Recording> =
        dir(ctx).listFiles { f -> f.extension == "m4a" }.orEmpty()
            .mapNotNull { audio ->
                val meta = metaFile(audio)
                if (!meta.exists()) return@mapNotNull null
                runCatching {
                    val j = JSONObject(meta.readText())
                    Recording(
                        audio = audio,
                        number = j.optString("number"),
                        name = if (j.isNull("name")) null else j.optString("name"),
                        incoming = j.optBoolean("incoming"),
                        startedAt = j.optLong("startedAt", audio.lastModified()),
                        durationMs = j.optLong("durationMs"),
                        starred = j.optBoolean("starred"),
                        note = j.optString("note"),
                    )
                }.getOrNull()
            }
            .sortedByDescending { it.startedAt }

    fun delete(rec: Recording) {
        rec.audio.delete()
        metaFile(rec.audio).delete()
        rec.transcriptFile.delete()
    }

    private fun metaFile(audio: File) = File(audio.parentFile, audio.nameWithoutExtension + ".json")
}
