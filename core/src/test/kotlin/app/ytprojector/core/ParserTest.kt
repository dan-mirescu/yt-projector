package app.ytprojector.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ParserTest {
    private val json = """{"id":"abc","title":"T","extractor_key":"Youtube","duration":100,"view_count":5,"like_count":null,"webpage_url":"https://y/abc","is_live":false,"formats":[
        {"format_id":"sb0","url":"u","protocol":"mhtml","vcodec":"none","acodec":"none"},
        {"format_id":"137","url":"u","protocol":"https","height":1080,"vcodec":"avc1","acodec":"none"},
        {"format_id":"140","url":"u","protocol":"https","vcodec":"none","acodec":"mp4a"},
        {"format_id":"18","url":"u18","protocol":"https","ext":"mp4","height":360,"fps":25,"tbr":294.1,"vcodec":"avc1","acodec":"mp4a","http_headers":{"User-Agent":"UA"}},
        {"format_id":"93","url":"u93","protocol":"m3u8_native","ext":"mp4","height":360,"fps":25,"tbr":900,"vcodec":"avc1","acodec":"mp4a"},
        {"format_id":"96","url":"u96","protocol":"m3u8_native","ext":"mp4","height":1080,"fps":60,"tbr":4500,"vcodec":"avc1","acodec":"mp4a"}
    ]}""".replace("\n", "")

    @Test fun keepsOnlyCombinedStreamsBestFirst() {
        val d = YtDlpParser.parse("[debug] noise\n$json\n")
        assertEquals(listOf("96", "18", "93"), d.formats.map { it.id })
        assertEquals("1080p60 · HLS · 4.5 Mbps", d.formats[0].label)
        assertEquals("360p · MP4 · 4 MB", d.formats[1].label)
        assertEquals("UA", d.formats[1].headers["User-Agent"])
        assertNull(d.likeCount)
        assertEquals(true, d.hasOtherStreams)
        assertEquals("https://i.ytimg.com/vi/abc/hqdefault.jpg", d.thumbnailUrl)
    }

    @Test fun picksBestStreamForTheTv() {
        val d = YtDlpParser.parse(json)
        assertEquals("96", d.bestFormat(true)?.id)
        assertEquals("96", d.bestFormat(null)?.id)
        assertEquals("18", d.bestFormat(false)?.id)
    }

    @Test fun mergesH264WithOriginalAacSound() {
        fun f(id: String, v: String, a: String, h: Int?, tbr: Int, ext: String, more: String = "") =
            """{"format_id":"$id","url":"u$id","protocol":"https","ext":"$ext","vcodec":"$v","acodec":"$a","height":$h,"fps":30,"tbr":$tbr,"filesize":1000000$more}"""
        val d = YtDlpParser.parse("""{"id":"r","title":"r","formats":[""" + listOf(
            f("139", "none", "mp4a.40.5", null, 48, "m4a", ""","language_preference":10"""),
            f("140", "none", "mp4a.40.2", null, 129, "m4a", ""","language_preference":10"""),
            f("140-drc", "none", "mp4a.40.2", null, 130, "m4a", ""","language_preference":10"""),
            f("140-1", "none", "mp4a.40.2", null, 131, "m4a", ""","language_preference":-1"""),
            f("251", "none", "opus", null, 140, "webm"),
            f("18", "avc1", "mp4a", 360, 300, "mp4"), f("134", "avc1", "none", 360, 300, "mp4"),
            f("136", "avc1", "none", 720, 900, "mp4"), f("137", "avc1", "none", 1080, 3000, "mp4"),
            f("248", "vp9", "none", 1080, 2500, "webm"), f("399", "av01", "none", 1080, 2000, "mp4"),
        ).joinToString(",") + "]}")
        assertEquals(listOf("137+140", "136+140", "18"), d.formats.map { it.id })
        assertEquals("u140", d.formats[0].audio?.url)
        assertEquals("1080p · MP4 · 2 MB", d.formats[0].label)
        assertEquals(listOf("136+140", "18"), d.fallbacksFor(d.formats[0]).map { it.id })
        assertEquals(emptyList(), d.fallbacksFor(d.formats[2]))
    }

    @Test fun acceptsDirectVideoLinks() {
        val d = YtDlpParser.parse("""{"id":"r","title":"r","formats":null,"url":"https://h/r.mp4","protocol":"https","format_id":"0","ext":"mp4"}""")
        assertEquals(listOf("https://h/r.mp4"), d.formats.map { it.url })
        assertEquals("Default (0) · MP4", d.formats[0].label)
    }

    @Test fun findsUrls() {
        assertEquals("https://youtu.be/x?si=1", VideoUrl.find("Watch this https://youtu.be/x?si=1 now"))
        assertEquals("https://m.youtube.com/watch?v=x", VideoUrl.find("m.youtube.com/watch?v=x"))
        assertNull(VideoUrl.find("hello"))
    }
}
