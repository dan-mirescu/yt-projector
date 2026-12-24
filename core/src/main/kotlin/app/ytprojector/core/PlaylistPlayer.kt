package app.ytprojector.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Finds a playable stream for an item; takes several seconds unless it was done recently. */
fun interface StreamResolver {
    /** Throws with a message for the user when there is none. */
    suspend fun resolve(item: PlaylistItem): MediaRequest
}

data class PlaylistState(
    val playlist: Playlist = Playlist(),
    /** The item that is on now; null while a video from outside the playlist plays, or nothing does. */
    val playingId: String? = null,
    val hasNext: Boolean = false,
    val hasPrevious: Boolean = false,
)

/** Plays the playlist: skipping, moving on by itself, and looking up the next video in time. */
class PlaylistPlayer(
    private val controller: PlaybackController,
    private val scope: CoroutineScope,
    private val resolver: StreamResolver,
    initial: Playlist = Playlist(),
) {
    private val _state = MutableStateFlow(PlaylistState())
    val state: StateFlow<PlaylistState> = _state.asStateFlow()

    private var lookup: Job? = null
    private var retry: () -> Unit = {}
    private var endedMediaId: Long? = null
    private var prefetchedId: String? = null

    init {
        update(initial, null)
        scope.launch { controller.state.collect(::onPlayerState) }
    }

    @Synchronized
    private fun update(playlist: Playlist = _state.value.playlist, playingId: String? = _state.value.playingId) {
        val playing = playingId?.takeIf { id -> playlist.items.any { it.id == id } }
        _state.value = PlaylistState(playlist, playing, playlist.next != null, previousOf(playlist, playing) != null)
    }

    /** During a video from outside the list, "previous" returns to the item it interrupted. */
    private fun previousOf(playlist: Playlist, playingId: String?) = if (playingId == null) playlist.current else playlist.previous

    // ---- editing ----

    @Synchronized
    fun enqueue(item: PlaylistItem) = _state.value.playlist.let { update(it.insert(it.items.size, item)) }

    @Synchronized
    fun move(id: String, toIndex: Int) = update(_state.value.playlist.move(id, toIndex))

    /** Removes an item and returns how to undo that. A video that is playing keeps playing. */
    @Synchronized
    fun remove(id: String): () -> Unit {
        val before = _state.value
        val index = before.playlist.items.indexOfFirst { it.id == id }
        if (index < 0) return {}
        val after = before.playlist.remove(id)
        update(after)
        return { restore(before, after.currentId) { it.insert(index, before.playlist.items[index]) } }
    }

    @Synchronized
    fun clear(): () -> Unit {
        val before = _state.value
        update(Playlist())
        return { restore(before, null) { it.copy(items = before.playlist.items + it.items) } }
    }

    @Synchronized
    private fun restore(before: PlaylistState, currentSince: String?, change: (Playlist) -> Playlist) {
        val now = _state.value
        val untouched = now.playlist.currentId == currentSince // otherwise playback has moved on since
        val restored = change(now.playlist)
        update(
            if (untouched) restored.copy(currentId = before.playlist.currentId) else restored,
            if (untouched) before.playingId.takeIf { controller.state.value.isActive } else now.playingId,
        )
    }

    // ---- playing ----

    @Synchronized
    fun play(id: String) {
        _state.value.playlist.items.firstOrNull { it.id == id }?.let { start(it, automatic = false) }
    }

    fun next() = skip(true)
    fun previous() = skip(false)

    @Synchronized
    fun skip(forward: Boolean) {
        val s = _state.value
        val target = if (forward) s.playlist.next else previousOf(s.playlist, s.playingId)
        target?.let { start(it, automatic = false) }
    }

    /** Plays a video right away without changing the list. If it is in the list, the list goes on from there. */
    @Synchronized
    fun playNow(pageUrl: String, title: String, thumbnailUrl: String?, find: suspend () -> MediaRequest) {
        val playlist = _state.value.playlist
        val item = playlist.current?.takeIf { it.pageUrl == pageUrl } ?: playlist.items.firstOrNull { it.pageUrl == pageUrl }
        lookup?.cancel()
        update(if (item != null) playlist.copy(currentId = item.id) else playlist, item?.id)
        retry = { playNow(pageUrl, title, thumbnailUrl, find) }
        lookUp(Pending(title, thumbnailUrl), find, controller::failPending)
    }

    /** The play/pause button. With nothing on, it starts the playlist where it was left. */
    @Synchronized
    fun toggle() {
        val player = controller.state.value
        when {
            player.media != null -> controller.toggle()
            player.pending != null -> if (player.error != null) retry() // otherwise it is already on its way
            else -> _state.value.playlist.let { it.current ?: it.next }?.let { start(it, automatic = false) }
        }
    }

    private fun start(item: PlaylistItem, automatic: Boolean, failures: Int = 0) {
        lookup?.cancel()
        update(_state.value.playlist.copy(currentId = item.id), item.id)
        retry = { start(item, automatic = false) }
        val find = suspend {
            if (!automatic) delay(SKIP_DELAY_MS) // pressing "next" several times should look up only the last
            resolver.resolve(item)
        }
        lookUp(Pending(item.title, item.thumbnailUrl), find) { pending, message ->
            onLookupFailed(item, pending, automatic, failures + 1, message)
        }
    }

    private fun lookUp(pending: Pending, find: suspend () -> MediaRequest, onFailure: (Pending, String) -> Unit) {
        controller.announce(pending)
        lookup = scope.launch {
            try {
                controller.loadPending(pending, find())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(pending, e.message ?: "This video can't be played")
            }
        }
    }

    @Synchronized
    private fun onLookupFailed(item: PlaylistItem, pending: Pending, automatic: Boolean, failures: Int, message: String) {
        if (controller.state.value.pending !== pending) return
        val next = _state.value.playlist.next
        // One deleted video should not end the evening, but without internet don't run through the whole list.
        if (automatic && failures < MAX_FAILURES && next != null && _state.value.playingId == item.id) {
            start(next, automatic = true, failures)
        } else {
            controller.failPending(pending, message)
        }
    }

    @Synchronized
    private fun onPlayerState(player: PlayerState) {
        // This can arrive late; act only on what is still true.
        if (player.rev != controller.state.value.rev) return
        val s = _state.value
        if (!player.isActive) {
            if (s.playingId != null) update(playingId = null)
            return
        }
        val media = player.media ?: return
        val next = s.playlist.next ?: return
        if (player.ended) {
            if (endedMediaId != media.id) {
                endedMediaId = media.id
                start(next, automatic = true)
            }
        } else if (player.playing && player.duration > 0 && player.duration - player.position < PREFETCH_SEC && prefetchedId != next.id) {
            prefetchedId = next.id
            scope.launch { runCatching { resolver.resolve(next) } } // the resolver remembers the result
        }
    }

    private val PlayerState.isActive get() = media != null || pending != null

    private companion object {
        const val SKIP_DELAY_MS = 400L
        const val PREFETCH_SEC = 90
        const val MAX_FAILURES = 3
    }
}
