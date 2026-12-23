package app.ytprojector

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import app.ytprojector.core.Playlist
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** Keeps the playlist in a small file; writes are atomic, so a crash can't leave half a list. */
class PlaylistStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "playlist.json"))

    fun load(): Playlist = try {
        Playlist.fromJson(file.readFully().decodeToString())
    } catch (_: FileNotFoundException) {
        Playlist()
    } catch (e: Exception) {
        Log.e("PlaylistStore", "Unreadable playlist", e)
        Playlist()
    }

    fun save(playlist: Playlist) {
        try {
            val out = file.startWrite()
            try {
                out.write(playlist.toJson().encodeToByteArray())
                file.finishWrite(out)
            } catch (e: IOException) {
                file.failWrite(out)
                throw e
            }
        } catch (e: IOException) {
            Log.e("PlaylistStore", "Could not save the playlist", e)
        }
    }
}
