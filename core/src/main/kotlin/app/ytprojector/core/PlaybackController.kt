package app.ytprojector.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Where the bytes come from. [refresh] gets a new URL when the old one has expired. */
class StreamSource(
    @Volatile var url: String,
    @Volatile var headers: Map<String, String> = emptyMap(),
    private val refresh: (() -> Pair<String, Map<String, String>>?)? = null,
) {
    private var lastRefresh = 0L

    /** Returns true if [url] now differs from [failedUrl]. */
    @Synchronized
    fun refreshFrom(failedUrl: String): Boolean {
        if (url != failedUrl) return true // another request already did it
        val now = System.nanoTime() / 1_000_000
        val refresh = refresh ?: return false
        if (lastRefresh != 0L && now - lastRefresh < MIN_REFRESH_INTERVAL_MS) return false
        lastRefresh = now
        val fresh = runCatching { refresh() }.getOrNull() ?: return false
        headers = fresh.second
        url = fresh.first
        return url != failedUrl
    }

    private companion object { const val MIN_REFRESH_INTERVAL_MS = 60_000L }
}

data class MediaRequest(
    val title: String,
    val thumbnailUrl: String?,
    val durationSec: Double,
    val isLive: Boolean,
    val qualityLabel: String,
    val kind: StreamKind,
    val mime: String,
    val source: StreamSource,
    /** Set when [source] has no sound: the phone combines the two into one file. */
    val audioSource: StreamSource? = null,
    /** Used instead when the TV can't play this one. */
    val fallback: MediaRequest? = null,
)

class Media(val id: Long, val request: MediaRequest)

/** The next video, while its stream is still being looked up. Compared by identity. */
class Pending(val title: String, val thumbnailUrl: String?)

/** What the TV's browser makes of a request for full screen. */
enum class FullscreenStatus {
    UNSUPPORTED,
    OFF,
    /** Browsers insist on a key press on the TV itself; the page is waiting for one. */
    WAITING,
    ON,
}

data class PlayerState(
    /** Bumped whenever something the TV must act on changes. */
    val rev: Long = 0,
    val media: Media? = null,
    /** Set instead of [media] between two videos. If [error] is also set, the lookup failed. */
    val pending: Pending? = null,
    val playing: Boolean = false,
    val seekSeq: Long = 0,
    val seekTo: Double = 0.0,
    val volume: Int = 100,
    val muted: Boolean = false,
    /** Wanted by the user; see [tvFullscreen] for what the TV did about it. */
    val fullscreen: Boolean = false,
    // Reported by the TV
    val position: Double = 0.0,
    val duration: Double = 0.0,
    val buffering: Boolean = false,
    val ended: Boolean = false,
    /** The browser refuses to start until someone presses a button on the TV. */
    val needsTvInput: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val tvConnected: Boolean = false,
    val tvSupportsHls: Boolean? = null,
    val tvFullscreen: FullscreenStatus = FullscreenStatus.UNSUPPORTED,
)

data class TvReport(
    val clientId: String,
    val supportsHls: Boolean,
    val mediaId: Long,
    val seekSeq: Long,
    val position: Double,
    val duration: Double,
    val buffering: Boolean,
    val blocked: Boolean,
    val ended: Boolean,
    val errorCode: Int,
    val fullscreen: FullscreenStatus = FullscreenStatus.UNSUPPORTED,
)

/**
 * The single source of truth. It holds the *desired* state rather than sending commands, so a TV that
 * missed messages, was reloaded, or was just switched on ends up in the right place by itself.
 */
class PlaybackController(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val lock = Object()
    private val _state = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = _state.asStateFlow()

    private var primaryTv: String? = null
    private val knownTvs = HashSet<String>()
    private var primarySeen = 0L
    private var nextMediaId = System.currentTimeMillis() // never reuse an id a TV may remember
    private var proxyError: String? = null

    private fun change(block: (PlayerState) -> PlayerState) = synchronized(lock) {
        val old = _state.value
        val new = block(old)
        if (new !== old) {
            _state.value = new.copy(rev = old.rev + 1)
            lock.notifyAll()
        }
    }

    fun load(request: MediaRequest) = change { it.withMedia(request, 0.0, null) }

    /** Ends the current video and shows on both screens which one is coming. */
    fun announce(pending: Pending) = change {
        it.copy(
            media = null, pending = pending, playing = true, position = 0.0, duration = 0.0, buffering = true,
            ended = false, needsTvInput = false, error = null, notice = null,
        )
    }

    /** Plays an announced video, unless the user has moved on to something else since. */
    fun loadPending(pending: Pending, request: MediaRequest) = change { if (it.pending === pending) it.withMedia(request, 0.0, null) else it }

    fun failPending(pending: Pending, message: String) = change {
        if (it.pending === pending) it.copy(error = message, playing = false, buffering = false) else it
    }

    private fun PlayerState.withMedia(request: MediaRequest, at: Double, notice: String?): PlayerState {
        proxyError = null
        return copy(
            media = Media(nextMediaId++, request), pending = null, playing = true, position = at, duration = request.durationSec,
            buffering = true, ended = false, needsTvInput = false, error = null, notice = notice,
        )
    }

    fun play() = change {
        when {
            it.media == null -> it
            it.error != null -> it.withMedia(it.media.request, it.position, null) // retry
            it.ended -> it.copy(playing = true).seekedTo(0.0)
            it.playing -> it
            else -> it.copy(playing = true)
        }
    }

    fun pause() = change { if (it.playing) it.copy(playing = false) else it }
    fun toggle() = if (state.value.playing && state.value.error == null) pause() else play()
    fun seekTo(seconds: Double) = change { if (it.media == null) it else it.seekedTo(seconds) }
    fun seekBy(delta: Double) = change { if (it.media == null) it else it.seekedTo(it.position + delta) }

    fun stop() = change {
        if (it.media == null && it.pending == null) it
        else it.copy(
            media = null, pending = null, playing = false, position = 0.0, duration = 0.0, buffering = false,
            ended = false, needsTvInput = false, error = null, notice = null,
        )
    }

    fun setVolume(volume: Int) = change { it.copy(volume = volume.coerceIn(0, 100), muted = false) }
    fun changeVolume(delta: Int) = setVolume(state.value.volume + delta)
    fun setFullscreen(on: Boolean) = change { if (it.fullscreen == on) it else it.copy(fullscreen = on) }
    fun toggleMute() = change { it.copy(muted = !it.muted) }

    private fun PlayerState.seekedTo(seconds: Double): PlayerState {
        val end = if (duration > 0) duration else Double.MAX_VALUE
        val target = if (seconds.isFinite()) seconds.coerceIn(0.0, end) else 0.0
        return copy(seekSeq = seekSeq + 1, seekTo = target, position = target, ended = false)
    }

    /** Remembers why the proxy failed; the TV itself only sees a generic playback error. */
    fun onProxyError(mediaId: Long, message: String) = synchronized(lock) {
        if (_state.value.media?.id == mediaId) proxyError = message
    }

    /** The TV page waits until a merged stream is ready; [error] is set if that failed. */
    fun onPrepared(mediaId: Long, error: String?) = change { s ->
        val fallback = s.media?.request?.fallback
        when {
            s.media?.id != mediaId || s.error != null -> s
            error == null -> s.copy() // a new revision makes the TV look again
            fallback != null -> s.withMedia(fallback, s.position, "$error. Using ${fallback.qualityLabel}")
            else -> s.copy(error = error, buffering = false)
        }
    }

    fun onReport(r: TvReport) = synchronized(lock) {
        // With several screens open, the newest drives the progress shown on the phone. (A reloaded page
        // counts as new, so it takes over from its former self at once.)
        val isNew = knownTvs.add(r.clientId)
        if (isNew || primaryTv == null || now() - primarySeen > TV_TIMEOUT_MS) primaryTv = r.clientId
        if (primaryTv != r.clientId) return@synchronized
        primarySeen = now()

        var s = _state.value.copy(tvConnected = true, tvSupportsHls = r.supportsHls, tvFullscreen = r.fullscreen)
        val media = s.media
        if (media != null && s.error == null) {
            val fallback = media.request.fallback
            val current = r.mediaId == media.id
            if (media.request.kind == StreamKind.HLS && !r.supportsHls && fallback != null) {
                return@synchronized change { s.withMedia(fallback, s.position, "This TV can't play HLS, using ${fallback.qualityLabel}") }
            }
            if (current && r.errorCode != 0) {
                if (fallback != null) {
                    return@synchronized change { s.withMedia(fallback, s.position, "That stream failed on the TV, using ${fallback.qualityLabel}") }
                }
                val reason = proxyError ?: TV_ERRORS[r.errorCode] ?: "The TV could not play this video"
                return@synchronized change { s.copy(error = reason, buffering = false) }
            }
            // Reports sent before the TV saw our latest load/seek would make the progress bar jump back.
            if (current && r.seekSeq == s.seekSeq) {
                if (r.ended && s.playing) {
                    return@synchronized change { s.copy(playing = false, ended = true, buffering = false, position = r.position) }
                }
                s = s.copy(
                    position = r.position,
                    duration = if (r.duration > 0) r.duration else s.duration,
                    buffering = r.buffering && !r.ended,
                    needsTvInput = r.blocked,
                )
            }
        }
        _state.value = s
    }

    /** Call regularly: notices when the TV has gone away. */
    fun checkTvTimeout() = synchronized(lock) {
        if (_state.value.tvConnected && now() - primarySeen > TV_TIMEOUT_MS) {
            primaryTv = null
            _state.value = _state.value.copy(
                tvConnected = false, buffering = false, needsTvInput = false, tvFullscreen = FullscreenStatus.UNSUPPORTED,
            )
        }
    }

    /** Blocks until the revision differs from [rev] or the timeout passes. */
    fun awaitChange(rev: Long, timeoutMs: Long): PlayerState = synchronized(lock) {
        if (_state.value.rev == rev) lock.wait(timeoutMs)
        _state.value
    }

    private companion object {
        const val TV_TIMEOUT_MS = 10_000L
        val TV_ERRORS = mapOf(
            2 to "The TV lost the connection to the stream",
            3 to "The TV could not decode this video",
            4 to "The TV does not support this stream",
        )
    }
}
