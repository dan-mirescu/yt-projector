package app.ytprojector

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.ytprojector.core.PlaylistItem
import app.ytprojector.core.StreamFormat
import app.ytprojector.core.VideoDetails
import app.ytprojector.core.VideoUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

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
    val player = app.player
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
                val result = app.loader.load(url)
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
        val (video, format) = selected() ?: return
        player.playNow(video.pageUrl, app.loader.request(video, format))
    }

    fun enqueue() {
        val (video, format) = selected() ?: return
        val isBest = format == video.bestFormat(controller.state.value.tvSupportsHls)
        player.enqueue(
            PlaylistItem(
                pageUrl = video.pageUrl, title = video.title, thumbnailUrl = video.thumbnailUrl,
                uploader = video.uploader, durationSec = video.durationSec,
                maxHeight = format.height.takeIf { !isBest && it > 0 },
            )
        )
    }

    private fun selected(): Pair<VideoDetails, StreamFormat>? {
        val state = _load.value
        return (state.video ?: return null) to (state.format ?: return null)
    }

    fun updateYtDlp() {
        app.scope.launch { runCatching { ytDlp.update() } }
    }
}
