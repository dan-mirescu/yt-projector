package app.ytprojector

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.ytprojector.core.MediaRequest
import app.ytprojector.core.StreamFormat
import app.ytprojector.core.StreamSource
import app.ytprojector.core.VideoDetails
import app.ytprojector.core.VideoUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

data class LoadState(
    val url: String = "",
    val loading: Boolean = false,
    val error: String? = null,
    val video: VideoDetails? = null,
    val format: StreamFormat? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as App
    val controller = app.controller
    val ytDlp = app.ytDlp
    val server = app.serverStatus.asStateFlow()

    private val _load = MutableStateFlow(LoadState())
    val load = _load.asStateFlow()
    private var loadJob: Job? = null

    init {
        app.scope.launch { runCatching { ytDlp.prepare() } } // failures are shown through ytDlp.status
    }

    fun setUrl(url: String) = _load.update { it.copy(url = url) }

    fun loadVideo() {
        val url = VideoUrl.find(_load.value.url)
        if (url == null) {
            _load.update { it.copy(error = "Enter a YouTube link") }
            return
        }
        loadJob?.cancel()
        _load.update { LoadState(url = url, loading = true) }
        loadJob = viewModelScope.launch {
            try {
                val result = ytDlp.extract(url)
                val video = result.video
                val format = video.bestFormat(controller.state.value.tvSupportsHls)
                _load.update { it.copy(loading = false, video = video, format = format, error = result.problem) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _load.update { it.copy(loading = false, error = YtDlp.describe(e)) }
            }
        }
    }

    fun selectFormat(format: StreamFormat) = _load.update { it.copy(format = format) }

    fun play() {
        val video = _load.value.video ?: return
        val format = _load.value.format ?: return
        val links = LinkRefresher(video.pageUrl)
        val fallback = video.fallbacksFor(format).foldRight(null as MediaRequest?) { f, next -> request(video, f, links, next) }
        controller.load(request(video, format, links, fallback))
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
                formats = runBlocking { ytDlp.extract(pageUrl) }.video.formats
                time = SystemClock.elapsedRealtime()
            }
            return formats.firstOrNull { it.id == id }
        }
    }

    fun updateYtDlp() {
        app.scope.launch { runCatching { ytDlp.update() } }
    }
}
