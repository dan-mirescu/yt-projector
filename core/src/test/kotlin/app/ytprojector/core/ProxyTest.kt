package app.ytprojector.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class ProxyTest {
    private val data = Random(1).nextBytes(500_000)
    private val upstream = MockWebServer()
    private val controller = PlaybackController()
    private val app = WebApp(controller)
    private val port = app.start(listOf(0))
    private val http = OkHttpClient()

    @AfterTest fun stop() { app.stop(); upstream.shutdown() }

    private fun get(path: String, range: String? = null) =
        http.newCall(Request.Builder().url("http://127.0.0.1:$port$path").apply { range?.let { header("Range", it) } }.build()).execute()

    private fun load(kind: StreamKind, source: StreamSource): String {
        controller.load(MediaRequest("T", null, 0.0, false, "q", kind, "video/mp4", source))
        return "/media/${controller.state.value.media!!.id}"
    }

    /** Serves [data] with ranges; optionally cuts connections short. */
    private fun serveData(cutAfter: Int? = null) {
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/expired") return MockResponse().setResponseCode(403)
                val m = Regex("bytes=(\\d*)-(\\d*)").find(request.getHeader("Range")!!)!!
                val from = m.groupValues[1].toIntOrNull() ?: (data.size - m.groupValues[2].toInt())
                val to = if (m.groupValues[1].isEmpty()) data.size - 1 else m.groupValues[2].toIntOrNull() ?: (data.size - 1)
                if (from >= data.size) return MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */${data.size}")
                val part = data.copyOfRange(from, to + 1)
                val r = MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes $from-$to/${data.size}")
                if (cutAfter == null || part.size <= cutAfter) return r.setBody(Buffer().write(part))
                return r.setBody(Buffer().write(part, 0, cutAfter)).setHeader("Content-Length", part.size)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
            }
        }
    }

    @Test fun relaysWholeFileAndRanges() {
        serveData()
        val path = load(StreamKind.MP4, StreamSource(upstream.url("/v").toString())) + "/video"
        get(path).use { assertEquals(200, it.code); assertContentEquals(data, it.body!!.bytes()) }
        get(path, "bytes=1000-1999").use {
            assertEquals(206, it.code)
            assertEquals("bytes 1000-1999/500000", it.header("Content-Range"))
            assertContentEquals(data.copyOfRange(1000, 2000), it.body!!.bytes())
        }
        get(path, "bytes=-100").use { assertContentEquals(data.copyOfRange(499_900, 500_000), it.body!!.bytes()) }
        get(path, "bytes=500000-").use { assertEquals(416, it.code) }
    }

    @Test fun resumesBrokenUpstream() {
        serveData(cutAfter = 150_000)
        val path = load(StreamKind.MP4, StreamSource(upstream.url("/v").toString())) + "/video"
        get(path, "bytes=7-").use { assertContentEquals(data.copyOfRange(7, data.size), it.body!!.bytes()) }
    }

    @Test fun refreshesExpiredUrl() {
        serveData()
        val source = StreamSource(upstream.url("/expired").toString()) { upstream.url("/v").toString() to emptyMap() }
        get(load(StreamKind.MP4, source) + "/video").use { assertContentEquals(data, it.body!!.bytes()) }
    }

    @Test fun rewritesPlaylistsAndServesSegments() {
        upstream.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = when (request.path) {
                "/hls/list.m3u8" -> MockResponse().setBody("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:5,\none.ts?x=1\n#EXTINF:5,\n${upstream.url("/abs/two.ts")}\n")
                "/hls/one.ts?x=1" -> MockResponse().setBody("one")
                "/abs/two.ts" -> MockResponse().setBody("two")
                "/hls/init.mp4" -> MockResponse().setBody("init")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val base = load(StreamKind.HLS, StreamSource(upstream.url("/hls/list.m3u8").toString()))
        val list = get("$base/index.m3u8").use { it.body!!.string() }
        assertEquals("#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-MAP:URI=\"seg/a0.bin\"\n#EXTINF:5,\nseg/7.ts\n#EXTINF:5,\nseg/8.ts\n", list)
        assertEquals("one", get("$base/seg/7.ts").use { it.body!!.string() })
        assertEquals("two", get("$base/seg/8.ts").use { it.body!!.string() })
        assertEquals("init", get("$base/seg/a0.bin").use { it.body!!.string() })
        assertEquals(404, get("$base/seg/99.ts").use { it.code })
    }

    @Test fun reportsUpstreamFailure() {
        serveData()
        val path = load(StreamKind.MP4, StreamSource(upstream.url("/expired").toString())) + "/video"
        assertEquals(502, get(path).use { it.code })
        assertEquals(404, get("/media/1/video").use { it.code })
    }
}
