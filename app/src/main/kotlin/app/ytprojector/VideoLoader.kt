package app.ytprojector

import android.os.SystemClock
import app.ytprojector.core.MediaRequest
import app.ytprojector.core.PlaybackController
import app.ytprojector.core.PlaylistItem
import app.ytprojector.core.StreamFormat
import app.ytprojector.core.StreamResolver
import app.ytprojector.core.StreamSource
import app.ytprojector.core.VideoDetails
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** Turns links into something playable, remembering recent results because yt-dlp is slow. */
class VideoLoader(private val ytDlp: YtDlp, private val controller: PlaybackController) : StreamResolver {
    private class Entry(val result: Extraction, val time: Long)

    private val recent = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Entry>) = size > 20
    }

    /** Always asks YouTube. */
    suspend fun load(url: String): Extraction = ytDlp.extract(url).also { remember(it, ageMs = 0) }

    fun remember(result: Extraction, ageMs: Long) {
        if (result.problem != null || ageMs !in 0..LINK_LIFETIME_MS) return
        synchronized(recent) { recent[result.video.pageUrl] = Entry(result, SystemClock.elapsedRealtime() - ageMs) }
    }

    /** A result whose links still work, from memory if possible. */
    suspend fun fresh(pageUrl: String): Extraction {
        synchronized(recent) { recent[pageUrl] }
            ?.takeIf { SystemClock.elapsedRealtime() - it.time < LINK_LIFETIME_MS }?.let { return it.result }
        return try {
            load(pageUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(YtDlp.describe(e), e)
        }
    }

    override suspend fun resolve(item: PlaylistItem): MediaRequest {
        val result = fresh(item.pageUrl)
        val format = result.video.formatFor(item.maxHeight, controller.state.value.tvSupportsHls)
        checkNotNull(format) { result.problem ?: "No playable stream found" }
        return request(result.video, format)
    }

    fun request(video: VideoDetails, format: StreamFormat): MediaRequest {
        val links = LinkRefresher(video.pageUrl)
        val fallback = video.fallbacksFor(format).foldRight(null as MediaRequest?) { f, next -> request(video, f, links, next) }
        return request(video, format, links, fallback)
    }

    private fun request(video: VideoDetails, format: StreamFormat, links: LinkRefresher, fallback: MediaRequest?) = MediaRequest(
        title = video.title,
        thumbnailUrl = video.thumbnailUrl,
        durationSec = video.durationSec,
        isLive = video.isLive,
        qualityLabel = format.label,
        kind = format.kind,
        mime = format.mime,
        source = StreamSource(format.url, format.headers) { links.fresh(format.id)?.let { it.url to it.headers } },
        audioSource = format.audio?.let { audio ->
            StreamSource(audio.url, audio.headers) { links.fresh(format.id)?.audio?.let { it.url to it.headers } }
        },
        fallback = fallback,
    )

    /** YouTube links expire after a few hours. Picture and sound expire together, so one lookup serves both. */
    private inner class LinkRefresher(private val pageUrl: String) {
        private var formats: List<StreamFormat> = emptyList()
        private var time = 0L

        @Synchronized // called on server threads, so blocking is fine
        fun fresh(id: String): StreamFormat? {
            if (time == 0L || SystemClock.elapsedRealtime() - time > 60_000) {
                formats = runBlocking { load(pageUrl) }.video.formats
                time = SystemClock.elapsedRealtime()
            }
            return formats.firstOrNull { it.id == id }
        }
    }

    private companion object { const val LINK_LIFETIME_MS = 3 * 60 * 60 * 1000L } // YouTube's last about 6 hours
}
