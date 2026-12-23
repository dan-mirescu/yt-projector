package app.ytprojector.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ControllerTest {
    private var time = 100_000L
    private val c = PlaybackController { time }
    private val s get() = c.state.value
    private val mp4 = MediaRequest("T", null, 100.0, false, "360p", StreamKind.MP4, "video/mp4", StreamSource("u"))
    private val hls = mp4.copy(kind = StreamKind.HLS, qualityLabel = "1080p", fallback = mp4)

    private fun report(
        client: String = "a", hls: Boolean = true, media: Long = s.media?.id ?: 0, seek: Long = s.seekSeq,
        pos: Double = 0.0, ended: Boolean = false, err: Int = 0,
    ) = c.onReport(TvReport(client, hls, media, seek, pos, 100.0, false, false, ended, err))

    @Test fun ignoresStalePositions() {
        c.load(mp4); report(pos = 10.0)
        val oldSeek = s.seekSeq
        c.seekTo(50.0)
        report(seek = oldSeek, pos = 11.0)
        assertEquals(50.0, s.position)
        report(pos = 51.0)
        assertEquals(51.0, s.position)
    }

    @Test fun replaysFromTheStartAfterTheEnd() {
        c.load(mp4); report(pos = 100.0, ended = true)
        assertTrue(s.ended); assertFalse(s.playing)
        c.toggle()
        assertTrue(s.playing); assertEquals(0.0, s.seekTo); assertFalse(s.ended)
    }

    @Test fun fallsBackWhenTvLacksHls() {
        c.load(hls); report(hls = false)
        assertEquals("360p", s.media?.request?.qualityLabel)
    }

    @Test fun fallsBackOnErrorKeepingPositionThenReportsAndRetries() {
        c.load(hls); report(pos = 42.0); report(pos = 42.0, err = 3)
        assertEquals("360p", s.media?.request?.qualityLabel)
        assertEquals(42.0, s.position); assertNull(s.error)
        val id = s.media!!.id
        c.onProxyError(id, "HTTP 403"); report(err = 4)
        assertEquals("HTTP 403", s.error)
        c.toggle()
        assertNull(s.error); assertNotEquals(id, s.media!!.id)
    }

    @Test fun newestScreenDrivesProgressUntilItLeaves() {
        c.load(mp4); report("a", pos = 5.0); report("b", pos = 1.0)
        assertEquals(1.0, s.position)
        report("a", pos = 7.0)
        assertEquals(1.0, s.position)
        time += 11_000; c.checkTvTimeout()
        assertFalse(s.tvConnected)
        report("a", pos = 17.0)
        assertEquals(17.0, s.position)
    }
}

class FullscreenTest {
    private var time = 100_000L
    private val c = PlaybackController { time }

    @Test fun keepsTheWishApartFromWhatTheTvDid() {
        fun report(fs: FullscreenStatus) = c.onReport(TvReport("a", true, 0, 0, 0.0, 0.0, false, false, false, 0, fs))
        report(FullscreenStatus.OFF)
        val rev = c.state.value.rev
        c.setFullscreen(true)
        assertTrue(c.state.value.rev > rev) // pushed to the TV
        report(FullscreenStatus.WAITING)
        assertTrue(c.state.value.fullscreen); assertEquals(FullscreenStatus.WAITING, c.state.value.tvFullscreen)
        c.stop()
        assertTrue(c.state.value.fullscreen) // lasts from one video to the next
        time += 11_000; c.checkTvTimeout()
        assertEquals(FullscreenStatus.UNSUPPORTED, c.state.value.tvFullscreen)
    }
}

class PrepareTest {
    private val c = PlaybackController()
    private val s get() = c.state.value
    private val file = MediaRequest("T", null, 100.0, false, "360p", StreamKind.MP4, "video/mp4", StreamSource("u"))

    @Test fun announcesReadinessAndFallsBackOnFailure() {
        c.load(file.copy(audioSource = StreamSource("a"), qualityLabel = "1080p", fallback = file))
        val (rev, id) = s.rev to s.media!!.id
        c.onPrepared(id, null)
        assertTrue(s.rev > rev); assertEquals(id, s.media!!.id)
        c.onPrepared(id, "broken")
        assertEquals("360p", s.media!!.request.qualityLabel)
        c.onPrepared(id, "late") // about media that is gone
        assertNull(s.error)
        c.onPrepared(s.media!!.id, "no")
        assertEquals("no", s.error)
    }
}
