package app.ytprojector

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.ytprojector.core.MediaRequest
import app.ytprojector.core.StreamFormat
import app.ytprojector.core.StreamKind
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
                val video = ytDlp.extract(url)
                val format = video.bestFormat(controller.state.value.tvSupportsHls)
                val error = if (format == null) NO_STREAMS else null
                _load.update { it.copy(loading = false, video = video, format = format, error = error) }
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
        val fallback = video.bestMp4().takeIf { format.kind == StreamKind.HLS }
        controller.load(request(video, format, fallback?.let { request(video, it, null) }))
    }

    private fun request(video: VideoDetails, format: StreamFormat, fallback: MediaRequest?) = MediaRequest(
        title = video.title,
        thumbnailUrl = video.thumbnailUrl,
        durationSec = video.durationSec,
        isLive = video.isLive,
        qualityLabel = format.label,
        kind = format.kind,
        mime = format.mime,
        source = StreamSource(format.url, format.headers) {
            // YouTube links expire after a few hours. Called on a server thread, so blocking is fine.
            runBlocking { ytDlp.extract(video.pageUrl) }.formats.firstOrNull { it.id == format.id }?.let { it.url to it.headers }
        },
        fallback = fallback,
    )

    fun updateYtDlp() {
        app.scope.launch { runCatching { ytDlp.update() } }
    }

    private companion object {
        const val NO_STREAMS = "YouTube offered no stream with both video and audio for this video. " +
            "Updating yt-dlp or changing the YouTube clients (yt-dlp button, top right) may help."
    }
}
