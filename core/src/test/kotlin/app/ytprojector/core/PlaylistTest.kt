package app.ytprojector.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun item(id: String) = PlaylistItem("url-$id", "Title $id", null, "Up \"$id\"", 100.0, null, id)
private fun list(ids: String, current: String? = null) = Playlist(ids.map { item(it.toString()) }, current)
private val Playlist.ids get() = items.joinToString("") { it.id }

class PlaylistTest {
    @Test fun survivesSaving() {
        val p = Playlist(listOf(item("a").copy(maxHeight = 720, uploader = null), item("b").copy(title = "Ünï \n\"x\"")), "b")
        assertEquals(p, Playlist.fromJson(p.toJson()))
        assertEquals(Playlist(), Playlist.fromJson(Playlist().toJson()))
    }

    @Test fun movesItemsToTheirFinalIndex() {
        assertEquals("bcad", list("abcd").move("a", 2).ids)
        assertEquals("dabc", list("abcd").move("d", 0).ids)
        assertEquals("abcd", list("abcd").move("x", 0).ids)
    }

    @Test fun keepsItsPlaceWhenTheCurrentItemIsRemoved() {
        assertEquals("c", list("abc", "b").remove("b").next?.id)
        assertEquals("b", list("abc", "a").remove("a").next?.id)
        assertEquals("c", list("abc", "b").remove("a").next?.id)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistPlayerTest {
    private val controller = PlaybackController()
    private val lookups = mutableListOf<String>()
    private var broken = ""

    private fun request(title: String) = MediaRequest(title, null, 100.0, false, "q", StreamKind.MP4, "video/mp4", StreamSource("u"))

    private fun TestScope.player(p: Playlist) = PlaylistPlayer(controller, backgroundScope, { item ->
        lookups += item.id
        if (item.id in broken) throw IllegalStateException("gone")
        request(item.id)
    }, p).also { runCurrent() }

    private fun TestScope.settle() { advanceTimeBy(1000); runCurrent() }
    private fun report(pos: Double, ended: Boolean = false) = controller.state.value.let {
        controller.onReport(TvReport("tv", true, it.media!!.id, it.seekSeq, pos, 100.0, false, false, ended, 0))
    }
    private val onNow get() = controller.state.value.media?.request?.title

    @Test fun movesOnByItselfAndStopsAtTheEnd() = runTest {
        val p = player(list("ab"))
        p.toggle(); settle()
        assertEquals("a", onNow); assertTrue(p.state.value.hasNext); assertFalse(p.state.value.hasPrevious)
        report(50.0); runCurrent()
        assertEquals(listOf("a", "b"), lookups) // looked up ahead of time
        report(100.0, ended = true); settle()
        assertEquals("b", onNow); assertEquals("b", p.state.value.playingId)
        report(100.0, ended = true); settle()
        assertEquals("b", onNow); assertTrue(controller.state.value.ended)
        p.enqueue(item("c")); settle()
        assertEquals("b", onNow); assertTrue(p.state.value.hasNext)
    }

    @Test fun quickSkipsLookUpOnlyTheLast() = runTest {
        val p = player(list("abcd", "a"))
        p.next(); p.next(); p.next()
        assertEquals("Title d", controller.state.value.pending?.title)
        settle()
        assertEquals(listOf("d"), lookups); assertEquals("d", onNow)
        p.previous(); settle()
        assertEquals("c", onNow)
    }

    @Test fun listContinuesAfterAVideoFromOutside() = runTest {
        val p = player(list("ab"))
        p.play("a"); settle()
        p.playNow("other", "Other", null) { request("other") }; runCurrent()
        assertNull(p.state.value.playingId); assertTrue(p.state.value.hasPrevious)
        report(100.0, ended = true); settle()
        assertEquals("b", onNow)
        p.playNow("url-a", "A", null) { request("a again") }; runCurrent()
        assertEquals("a", p.state.value.playingId)
    }

    @Test fun skipsBrokenVideosOnlyWhenUnattended() = runTest {
        broken = "bc"
        val p = player(list("abcd"))
        p.play("a"); settle()
        report(100.0, ended = true); settle()
        assertEquals("d", onNow)
        p.play("b"); settle()
        assertNull(onNow); assertEquals("gone", controller.state.value.error)
        broken = ""
        p.toggle(); settle() // retry
        assertEquals("b", onNow)
    }

    @Test fun retriesTheVideoThatFailedRatherThanTheList() = runTest {
        val p = player(list("ab", "a"))
        var online = false
        p.playNow("other", "Other", null) { check(online) { "offline" }; request("other") }; settle()
        assertEquals("offline", controller.state.value.error)
        online = true
        p.toggle(); settle()
        assertEquals("other", onNow); assertNull(p.state.value.playingId)
    }

    @Test fun givesUpAfterSeveralFailures() = runTest {
        broken = "bcdef"
        val p = player(list("abcdef"))
        p.play("a"); settle(); report(5.0); lookups.clear()
        report(100.0, ended = true); settle()
        assertEquals(listOf("b", "c", "d"), lookups); assertEquals("gone", controller.state.value.error)
        assertEquals("d", p.state.value.playlist.currentId)
    }

    @Test fun stoppingCancelsTheLookup() = runTest {
        val p = player(list("ab"))
        p.play("a"); controller.stop(); settle()
        assertNull(onNow); assertNull(p.state.value.playingId)
        assertEquals("a", p.state.value.playlist.currentId) // "play" resumes here
    }

    @Test fun undoRestoresPlaceAndPlayingItem() = runTest {
        val p = player(list("abc"))
        p.play("b"); settle()
        val before = p.state.value
        val undoRemove = p.remove("b")
        assertEquals("b", onNow); assertEquals("ac", p.state.value.playlist.ids); assertNull(p.state.value.playingId)
        undoRemove(); assertEquals(before, p.state.value)
        val undoClear = p.clear()
        assertFalse(p.state.value.hasNext); assertEquals("b", onNow)
        undoClear(); assertEquals(before, p.state.value)
    }
}
