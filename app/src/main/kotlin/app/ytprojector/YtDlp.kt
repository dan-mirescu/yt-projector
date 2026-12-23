package app.ytprojector

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import app.ytprojector.core.VideoDetails
import app.ytprojector.core.YtDlpParser
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

data class YtDlpStatus(val version: String? = null, val busy: String? = null, val message: String? = null)

/**
 * Runs the yt-dlp package. The APK only carries a starting version; updates are downloaded from yt-dlp's
 * GitHub releases into the app's private storage.
 */
class YtDlp(private val context: Context) {
    private val prefs = context.getSharedPreferences("yt-dlp", Context.MODE_PRIVATE)
    private val mutex = Mutex() // the package must not be replaced while it runs
    private val _status = MutableStateFlow(YtDlpStatus())
    val status: StateFlow<YtDlpStatus> = _status.asStateFlow()

    var nightly: Boolean
        get() = prefs.getBoolean("nightly", false)
        set(value) = prefs.edit { putBoolean("nightly", value) }

    /**
     * YouTube serves streams with both audio and video only to some of its clients, and which ones changes
     * over time, so this can be edited in the app.
     */
    var playerClients: String
        get() = prefs.getString("clients", null) ?: DEFAULT_CLIENTS
        set(value) = prefs.edit { putString("clients", value.filterNot { it.isWhitespace() }.ifEmpty { null }) }

    /** Unpacks yt-dlp on first use, and updates it if that hasn't been done today. */
    suspend fun prepare() = exclusive {
        initialize()
        if (System.currentTimeMillis() - prefs.getLong("checked", 0) > TimeUnit.DAYS.toMillis(1)) updateLocked()
    }

    suspend fun update() = exclusive {
        initialize()
        updateLocked()
    }

    suspend fun extract(url: String): VideoDetails = exclusive {
        initialize()
        val request = YoutubeDLRequest(url).apply {
            addOption("--dump-single-json")
            addOption("--no-playlist")
            addOption("--playlist-items", "1")
            addOption("--no-warnings")
            addOption("--ignore-no-formats-error") // still show title etc. when nothing is playable
            addOption("--force-ipv4") // must match StreamProxy
            addOption("--socket-timeout", "20")
            // Keeps YouTube's player script between runs; solving it is the slow part.
            addOption("--cache-dir", File(context.cacheDir, "yt-dlp").absolutePath)
            addOption("--extractor-args", "youtube:player_client=$playerClients")
        }
        YtDlpParser.parse(YoutubeDL.getInstance().execute(request, null, null).out)
    }

    private suspend fun <T> exclusive(block: () -> T): T =
        withContext(Dispatchers.IO) { mutex.withLock { block() } }

    private fun initialize() {
        if (_status.value.version != null) return
        _status.value = YtDlpStatus(busy = "Preparing yt-dlp…")
        try {
            YoutubeDL.getInstance().init(context)
            _status.value = YtDlpStatus(version = readVersion())
        } catch (e: Exception) {
            _status.value = YtDlpStatus(message = "yt-dlp could not start: ${e.message}")
            throw e
        }
    }

    private fun readVersion(): String {
        val request = YoutubeDLRequest(emptyList<String>()).apply { addOption("--version") }
        return YoutubeDL.getInstance().execute(request, null, null).out.trim().lines().last()
    }

    /** Never throws: the installed version stays in place when anything goes wrong. */
    private fun updateLocked() {
        val old = _status.value.version
        _status.value = YtDlpStatus(version = old, busy = "Updating yt-dlp…")
        val installed = File(context.noBackupFilesDir, "${YoutubeDL.baseName}/${YoutubeDL.ytdlpDirName}/${YoutubeDL.ytdlpBin}")
        val backup = File(context.cacheDir, "yt-dlp.backup")
        _status.value = try {
            installed.copyTo(backup, overwrite = true)
            val channel = if (nightly) YoutubeDL.UpdateChannel.NIGHTLY else YoutubeDL.UpdateChannel.STABLE
            YoutubeDL.getInstance().updateYoutubeDL(context, channel)
            val new = readVersion()
            prefs.edit { putLong("checked", System.currentTimeMillis()) }
            YtDlpStatus(version = new, message = if (new == old) "yt-dlp is up to date" else "Updated to $new")
        } catch (e: Exception) {
            Log.w("YtDlp", "Update failed", e)
            if (backup.exists()) runCatching { backup.copyTo(installed, overwrite = true) }
            YtDlpStatus(version = old, message = "Update failed: ${(e.cause ?: e).message}")
        } finally {
            backup.delete()
        }
    }

    companion object {
        const val DEFAULT_CLIENTS = "default,web_embedded,mweb"

        fun describe(e: Throwable): String = when (e) {
            // stderr also carries warnings; the reason is on the last ERROR line
            is YoutubeDLException -> e.message.orEmpty().lines().lastOrNull { it.startsWith("ERROR:") }
                ?.removePrefix("ERROR:")?.trim() ?: e.message.orEmpty().trim().takeLast(500)
            else -> e.message ?: e.javaClass.simpleName
        }
    }
}
