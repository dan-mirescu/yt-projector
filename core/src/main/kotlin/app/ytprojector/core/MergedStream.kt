package app.ytprojector.core

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

/** Reads bytes [first]..[last] of a source; may return fewer at the end of the file. */
internal typealias RangeFetcher = (source: StreamSource, first: Long, last: Long) -> ByteArray

/**
 * Presents a video-only and an audio-only YouTube file as one ordinary MP4 with a known size, so the TV can
 * play and seek it like any file. Nothing is converted: the phone reads the index of every fragment up
 * front (about 1% of the data), builds the header, and then fetches media as the TV asks for it.
 */
internal class MergedStream private constructor(
    private val sources: List<StreamSource>,
    private val file: VirtualMp4,
    private val fetch: RangeFetcher,
    private val pool: ExecutorService,
) {
    val size get() = file.size

    /** Recently used fragments. The TV reads small interleaved pieces; YouTube is asked for whole fragments. */
    private val cache = object : LinkedHashMap<Pair<Int, Int>, Future<ByteArray>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Pair<Int, Int>, Future<ByteArray>>) = size > CACHED_FRAGMENTS
    }

    private fun fragment(track: Int, index: Int): Future<ByteArray>? = synchronized(cache) {
        val f = file.tracks[track].fragments.getOrNull(index) ?: return null
        val key = track to index
        cache[key]?.let { cached -> if (!cached.failed()) return cached }
        pool.submit<ByteArray> {
            val bytes = fetch(sources[track], f.offset, f.offset + f.length - 1)
            if (bytes.size != f.length) throw IOException("Incomplete fragment")
            bytes
        }.also { cache[key] = it }
    }

    private fun Future<ByteArray>.failed() = isDone && (isCancelled || runCatching { get() }.isFailure)

    /** Waits for the data that covers [first], so that errors surface before any headers are sent. */
    fun prepare(first: Long) {
        pieceAt(first)?.let { await(fragment(it.track, it.fragment)!!) }
    }

    fun write(out: OutputStream, first: Long, last: Long) {
        var p = first
        if (p < file.header.size) {
            val n = minOf(file.header.size - p, last - p + 1).toInt()
            out.write(file.header, p.toInt(), n)
            p += n
        }
        while (p <= last) {
            val piece = pieceAt(p) ?: return
            val data = fragment(piece.track, piece.fragment)!!
            fragment(piece.track, piece.fragment + 1) // read ahead
            val skip = (p - piece.start).toInt()
            val n = minOf((piece.length - skip).toLong(), last - p + 1).toInt()
            out.write(await(data), piece.offsetInFragment + skip, n)
            p += n
        }
    }

    private fun pieceAt(position: Long): Piece? {
        if (position < file.header.size || position >= size) return null
        var low = 0
        var high = file.pieces.size - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (file.pieces[mid].start <= position) low = mid else high = mid - 1
        }
        return file.pieces[low]
    }

    companion object {
        private const val CACHED_FRAGMENTS = 8
        private const val HEAD_BYTES = 64 * 1024L
        private const val MOOF_BYTES = 8 * 1024L // enough for nearly all, so one request per fragment

        fun open(sources: List<StreamSource>, fetch: RangeFetcher, pool: ExecutorService): MergedStream {
            val indexes = sources.map { source -> source to pool.submit<Pair<TrackReader, List<LongRange>>> { readHead(source, fetch) } }
                .map { (source, head) -> source to await(head) }
            val tracks = indexes.map { (source, head) ->
                val (track, segments) = head
                val pending = segments.map { segment -> pool.submit<List<Pair<Box, Long>>> { readMoofs(source, segment, fetch) } }
                try {
                    pending.forEach { moofs -> await(moofs).forEach { (moof, offset) -> track.add(moof, offset) } }
                } finally {
                    pending.forEach { it.cancel(true) } // only matters after a failure
                }
                if (track.sizes.size == 0) throw IOException("MP4: no samples")
                track
            }
            return MergedStream(sources, VirtualMp4(tracks), fetch, pool)
        }

        private fun <T> await(f: Future<T>): T = try {
            f.get()
        } catch (e: ExecutionException) {
            throw e.cause as? IOException ?: IOException(e.cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Interrupted")
        }

        /** Reads moov (codec setup) and sidx (the position of every segment). */
        private fun readHead(source: StreamSource, fetch: RangeFetcher): Pair<TrackReader, List<LongRange>> {
            var data = fetch(source, 0, HEAD_BYTES - 1)
            val needed = run {
                var p = 0L
                while (p < data.size) {
                    val (type, _, size) = boxHeader(data, p.toInt()) ?: break
                    p += size
                    if (type == "sidx") return@run p
                    if (type == "moof" || type == "mdat") break
                }
                throw IOException("MP4: no segment index")
            }
            if (needed > 16 * 1024 * 1024) throw IOException("MP4: index too large")
            if (needed > data.size) data += fetch(source, data.size.toLong(), needed - 1)

            val sidx = boxes(data).first { it.type == "sidx" }
            val v1 = data.u8(sidx.body) == 1
            var p = sidx.body + 12
            var position = sidx.end + if (v1) data.i64(p + 8) else data.u32(p + 4)
            p += if (v1) 16 else 8
            val count = data.i32(p) and 0xffff
            p += 4
            if (p + count * 12 > sidx.end) throw IOException("MP4: damaged segment index")
            val segments = (0 until count).map { i ->
                val reference = data.i32(p + i * 12)
                if (reference < 0) throw IOException("MP4: nested segment index")
                (position until position + reference).also { position += reference }
            }
            return TrackReader(data) to segments
        }

        private fun readMoofs(source: StreamSource, segment: LongRange, fetch: RangeFetcher): List<Pair<Box, Long>> = buildList {
            var data = ByteArray(0)
            var at = 0L // position of data in the file
            var p = segment.first
            while (p <= segment.last) {
                if (p < at || p + 16 > at + data.size) {
                    data = fetch(source, p, minOf(p + MOOF_BYTES - 1, segment.last))
                    at = p
                }
                val (type, _, size) = boxHeader(data, (p - at).toInt()) ?: throw IOException("MP4: damaged segment")
                if (type == "moof") {
                    if (size > 4 * 1024 * 1024) throw IOException("MP4: moof too large")
                    if (p + size > at + data.size) {
                        data = fetch(source, p, p + size - 1)
                        at = p
                    }
                    add((boxes(data, (p - at).toInt()).firstOrNull() ?: throw IOException("MP4: damaged moof")) to p)
                }
                p += size // skips the media data
            }
        }
    }
}
