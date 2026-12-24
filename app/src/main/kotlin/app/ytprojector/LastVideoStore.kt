package app.ytprojector

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.core.content.edit
import app.ytprojector.core.YtDlpParser
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** What the Video tab showed last. [ageMs] tells how old the stream links in it are. */
class LastVideo(val url: String, val extraction: Extraction, val formatId: String?, val ageMs: Long)

/** Keeps yt-dlp's own output, so that there is no second description of a video to maintain. */
class LastVideoStore(context: Context) {
    private val prefs = context.getSharedPreferences("last-video", Context.MODE_PRIVATE)
    private val file = AtomicFile(File(context.filesDir, "last-video.json"))

    @Synchronized
    fun load(): LastVideo? {
        val url = prefs.getString("url", null) ?: return null
        return try {
            val json = file.readFully().decodeToString()
            LastVideo(
                url, Extraction(YtDlpParser.parse(json), prefs.getString("problem", null), json),
                prefs.getString("format", null), System.currentTimeMillis() - prefs.getLong("time", 0),
            )
        } catch (_: FileNotFoundException) {
            null
        } catch (e: Exception) {
            Log.e("LastVideoStore", "Unreadable video", e)
            null
        }
    }

    @Synchronized
    fun save(url: String, extraction: Extraction, formatId: String?) {
        try {
            val out = file.startWrite()
            try {
                out.write(extraction.json.encodeToByteArray())
                file.finishWrite(out)
            } catch (e: IOException) {
                file.failWrite(out)
                throw e
            }
            prefs.edit {
                putString("url", url)
                putString("problem", extraction.problem)
                putString("format", formatId)
                putLong("time", System.currentTimeMillis())
            }
        } catch (e: IOException) {
            Log.e("LastVideoStore", "Could not save the video", e)
        }
    }

    fun saveFormat(formatId: String) = prefs.edit { putString("format", formatId) }
}
