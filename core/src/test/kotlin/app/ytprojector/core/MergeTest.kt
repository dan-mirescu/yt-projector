package app.ytprojector.core

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The fixtures are 11 s fragmented files laid out like YouTube's (ffmpeg -movflags +dash+global_sidx…). */
class MergeTest {
    private val pool = Executors.newFixedThreadPool(4)
    private val files = listOf("video.mp4", "audio.m4a").map { javaClass.getResourceAsStream("/$it")!!.readBytes() }
    private val sources = listOf(StreamSource("0"), StreamSource("1"))
    private var requested = 0L

    @AfterTest fun stop() { pool.shutdownNow() }

    private val fetch: RangeFetcher = { s, first, last ->
        val file = files[s.url.toInt()]
        val end = minOf(last + 1, file.size.toLong()).toInt()
        synchronized(this) { requested += end - first }
        file.copyOfRange(first.toInt(), end)
    }

    private fun MergedStream.read(first: Long, last: Long) =
        ByteArrayOutputStream().also { prepare(first); write(it, first, last) }.toByteArray()

    /** Every sample in decoding order, found through the file's own tables as a player would. */
    private fun samples(file: ByteArray, trak: Box): List<ByteArray> {
        val stbl = trak.need("mdia").need("minf").need("stbl")
        fun table(type: String) = stbl.need(type).body + 4
        val stco = table("stco"); val stsc = table("stsc"); val stsz = table("stsz")
        val runs = (0 until file.i32(stsc)).map { file.i32(stsc + 4 + it * 12) to file.i32(stsc + 8 + it * 12) }
        var sample = 0
        return (1..file.i32(stco)).flatMap { chunk ->
            var p = file.i32(stco + 4 * chunk)
            List(runs.last { it.first <= chunk }.second) {
                val size = file.i32(stsz + 8 + 4 * sample++)
                file.copyOfRange(p, p + size).also { p += size }
            }
        }.also { assertEquals(file.i32(stsz + 4), sample) }
    }

    @Test fun mergedFileHoldsTheSameMedia() {
        val stream = MergedStream.open(sources, fetch, pool)
        val out = stream.read(0, stream.size - 1)
        assertEquals(stream.size, out.size.toLong())
        assertEquals(listOf("ftyp", "moov", "mdat"), boxes(out).map { it.type })
        val moov = boxes(out)[1]
        val traks = moov.children().filter { it.type == "trak" }
        assertEquals(11_000, out.i32(moov.need("mvhd").body + 16) / 100 * 100)
        for ((source, trak) in files zip traks) {
            // In the source the samples are simply everything inside its mdat boxes.
            val expected = boxes(source).filter { it.type == "mdat" }.map { source.copyOfRange(it.body, it.end) }.reduce(ByteArray::plus)
            assertContentEquals(expected, samples(out, trak).reduce(ByteArray::plus))
        }
        // 110 frames, a keyframe every 30
        assertEquals(110, samples(out, traks[0]).size)
        val stss = traks[0].need("mdia").need("minf").need("stbl").need("stss")
        assertEquals(listOf(1, 31, 61, 91), (0 until out.i32(stss.body + 4)).map { out.i32(stss.body + 8 + it * 4) })
    }

    @Test fun anyRangeMatchesTheWholeFile() {
        val stream = MergedStream.open(sources, fetch, pool)
        val whole = stream.read(0, stream.size - 1)
        for (first in 0 until stream.size step 997) {
            val last = minOf(first + 2500, stream.size - 1)
            assertContentEquals(whole.copyOfRange(first.toInt(), last.toInt() + 1), stream.read(first, last))
        }
    }

    @Test fun reportsUnusableInput() {
        val broken: RangeFetcher = { _, _, _ -> "<html>not a video</html>".toByteArray() }
        assertFailsWith<IOException> { MergedStream.open(sources, broken, pool) }
        val truncated: RangeFetcher = { s, first, last -> if (first == 0L) fetch(s, first, last).copyOf(500) else ByteArray(0) }
        assertFailsWith<IOException> { MergedStream.open(sources, truncated, pool) }
        assertTrue(!pool.isShutdown)
    }
}
