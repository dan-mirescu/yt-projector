package app.ytprojector.core

import java.io.ByteArrayOutputStream
import java.io.IOException

/** Just enough MP4 (ISO/IEC 14496-12) to read YouTube's fragmented files and write a classic one. */
internal class Box(val data: ByteArray, val start: Int, val type: String, val headerSize: Int, val end: Int) {
    val body get() = start + headerSize
    fun children(from: Int = body) = boxes(data, from, end)
    fun child(type: String) = children().firstOrNull { it.type == type }
    fun need(type: String) = child(type) ?: throw IOException("MP4: no $type in ${this.type}")
    fun bytes() = data.copyOfRange(start, end)
}

internal fun ByteArray.u8(p: Int) = this[p].toInt() and 0xff
internal fun ByteArray.i32(p: Int) = (u8(p) shl 24) or (u8(p + 1) shl 16) or (u8(p + 2) shl 8) or u8(p + 3)
internal fun ByteArray.u32(p: Int) = i32(p).toLong() and 0xffffffffL
internal fun ByteArray.i64(p: Int) = (u32(p) shl 32) or u32(p + 4)

/** Box size and type at [p], or null when even the header is not there. A size may exceed the data. */
internal fun boxHeader(d: ByteArray, p: Int): Triple<String, Int, Long>? {
    if (p + 8 > d.size) return null
    val type = String(d, p + 4, 4, Charsets.ISO_8859_1)
    val size = d.u32(p)
    if (size != 1L) return if (size < 8) null else Triple(type, 8, size)
    return if (p + 16 > d.size) null else Triple(type, 16, d.i64(p + 8))
}

/** The complete boxes between [from] and [to]. */
internal fun boxes(d: ByteArray, from: Int = 0, to: Int = d.size): List<Box> = buildList {
    var p = from
    while (true) {
        val (type, header, size) = boxHeader(d, p) ?: break
        if (size < header || p + size > to) break
        add(Box(d, p, type, header, (p + size).toInt()))
        p += size.toInt()
    }
}

/** A growable int array: a long video has several hundred thousand samples. */
internal class IntList {
    private var a = IntArray(1024)
    var size = 0; private set
    fun add(v: Int) { if (size == a.size) a = a.copyOf(size * 2); a[size++] = v }
    operator fun get(i: Int) = a[i]
    operator fun set(i: Int, v: Int) { a[i] = v }
}

/** A run of consecutive samples in the source file. */
internal class Fragment(val offset: Long, val length: Int, val firstSample: Int, val sampleCount: Int)

/** One track of a fragmented MP4, collected fragment by fragment. */
internal class TrackReader(initData: ByteArray) {
    private val moov = boxes(initData).firstOrNull { it.type == "moov" } ?: throw IOException("MP4: no moov")
    private val trak = moov.need("trak")
    private val mdia = trak.need("mdia")
    private val minf = mdia.need("minf")
    val handler = mdia.need("hdlr")
    val isVideo = String(initData, handler.body + 8, 4, Charsets.ISO_8859_1) == "vide"
    val timescale: Long = mdia.need("mdhd").let { initData.u32(it.body + if (initData.u8(it.body) == 1) 20 else 12) }
    val mediaHeader = minf.children().first { it.type == "vmhd" || it.type == "smhd" }
    val dinf = minf.need("dinf")
    val stsd = minf.need("stbl").need("stsd")
    /** The last 44 bytes of tkhd: transformation matrix, width and height. */
    val geometry: ByteArray = trak.need("tkhd").let { initData.copyOfRange(it.end - 44, it.end) }
    /** Media time at which presentation starts, from the first real edit. */
    val editStart: Long = trak.child("edts")?.child("elst")?.let { e ->
        val v1 = initData.u8(e.body) == 1
        (0 until initData.i32(e.body + 4)).map { i ->
            if (v1) initData.i64(e.body + 8 + i * 20 + 8) else initData.i32(e.body + 8 + i * 12 + 4).toLong()
        }.firstOrNull { it >= 0 }
    } ?: 0L

    private val trex = moov.child("mvex")?.child("trex")
    private fun trexDefault(index: Int) = trex?.let { it.data.i32(it.body + 8 + index * 4) } ?: 0

    val sizes = IntList()
    val durations = IntList()
    val compositionOffsets = IntList()
    val keyframes = IntList() // zero-based
    val fragments = ArrayList<Fragment>()
    var duration = 0L; private set // of all samples so far, in timescale units
    private var baseTime = -1L

    /** Reads one moof that starts at [moofOffset] in the source file. */
    fun add(moof: Box, moofOffset: Long) {
        val d = moof.data
        for (traf in moof.children().filter { it.type == "traf" }) {
            val tfhd = traf.need("tfhd")
            val flags = d.i32(tfhd.body) and 0xffffff
            var p = tfhd.body + 8
            var base = moofOffset
            if (flags and 0x1 != 0) { base = d.i64(p); p += 8 }
            if (flags and 0x2 != 0) p += 4
            var defaultDuration = trexDefault(2)
            var defaultSize = trexDefault(3)
            var defaultFlags = trexDefault(4)
            if (flags and 0x8 != 0) { defaultDuration = d.i32(p); p += 4 }
            if (flags and 0x10 != 0) { defaultSize = d.i32(p); p += 4 }
            if (flags and 0x20 != 0) defaultFlags = d.i32(p)

            traf.child("tfdt")?.let {
                val time = if (d.u8(it.body) == 1) d.i64(it.body + 4) else d.u32(it.body + 4)
                if (baseTime < 0) baseTime = time
                // Stretch the previous sample over any gap so that audio and video can't drift apart.
                val gap = time - baseTime - duration
                if (sizes.size > 0 && gap != 0L && durations[sizes.size - 1] + gap in 1..Int.MAX_VALUE.toLong()) {
                    durations[sizes.size - 1] = (durations[sizes.size - 1] + gap).toInt()
                    duration += gap
                }
            }

            var dataEnd = base
            for (trun in traf.children().filter { it.type == "trun" }) {
                val f = d.i32(trun.body) and 0xffffff
                val count = d.i32(trun.body + 4)
                var q = trun.body + 8
                val offset = if (f and 0x1 != 0) (base + d.i32(q)).also { q += 4 } else dataEnd
                val firstFlags = if (f and 0x4 != 0) d.i32(q).also { q += 4 } else null
                val perSample = 4 * Integer.bitCount(f and 0xf00)
                if (count < 0 || q + count.toLong() * perSample > trun.end) throw IOException("MP4: damaged trun")
                val first = sizes.size
                var length = 0L
                for (i in 0 until count) {
                    val sampleDuration = if (f and 0x100 != 0) d.i32(q).also { q += 4 } else defaultDuration
                    val size = if (f and 0x200 != 0) d.i32(q).also { q += 4 } else defaultSize
                    var sampleFlags = if (f and 0x400 != 0) d.i32(q).also { q += 4 } else defaultFlags
                    if (i == 0 && firstFlags != null) sampleFlags = firstFlags
                    compositionOffsets.add(if (f and 0x800 != 0) d.i32(q).also { q += 4 } else 0)
                    if (sampleFlags and 0x10000 == 0) keyframes.add(sizes.size)
                    sizes.add(size)
                    durations.add(sampleDuration)
                    duration += sampleDuration
                    length += size
                }
                if (length > MAX_FRAGMENT) throw IOException("MP4: fragment too large")
                if (count > 0) fragments += Fragment(offset, length.toInt(), first, count)
                dataEnd = offset + length
            }
        }
    }

    private companion object { const val MAX_FRAGMENT = 64L * 1024 * 1024 }
}

/** Where a stretch of the virtual file comes from. */
internal class Piece(val start: Long, val track: Int, val fragment: Int, val offsetInFragment: Int, val length: Int, val samples: Int)

/** The layout of a classic "fast start" MP4 made of the samples of [tracks]; the media itself is not touched. */
internal class VirtualMp4(val tracks: List<TrackReader>) {
    /** Everything before the media data. */
    val header: ByteArray
    val pieces: List<Piece>
    val size: Long

    init {
        // Alternate between the tracks about once a second: weak players only buffer a little of each.
        class Draft(val time: Double, val track: Int, val fragment: Int, val offset: Int, val length: Int, val samples: Int)
        val drafts = tracks.flatMapIndexed { t, track ->
            var time = 0L
            track.fragments.flatMapIndexed { f, fragment ->
                buildList {
                    var pieceTime = time; var offset = 0; var length = 0; var samples = 0
                    for (i in 0 until fragment.sampleCount) {
                        val s = fragment.firstSample + i
                        length += track.sizes[s]; samples++; time += track.durations[s]
                        if (time - pieceTime >= track.timescale || i == fragment.sampleCount - 1) {
                            add(Draft(pieceTime.toDouble() / track.timescale, t, f, offset, length, samples))
                            offset += length; length = 0; samples = 0; pieceTime = time
                        }
                    }
                }
            }
        }.sortedBy { it.time } // stable, so the first track leads
        val dataSize = drafts.sumOf { it.length.toLong() }
        val large = dataSize > 0xf0000000L

        // Chunk offsets depend on the header's size, but its size does not depend on their values.
        fun layout(at: Long): List<Piece> {
            var p = at
            return drafts.map { Piece(p, it.track, it.fragment, it.offset, it.length, it.samples).also { _ -> p += it.length } }
        }
        val headerSize = buildHeader(layout(0), dataSize, large).size
        pieces = layout(headerSize.toLong())
        header = buildHeader(pieces, dataSize, large)
        check(header.size == headerSize)
        size = headerSize + dataSize
    }

    private fun buildHeader(pieces: List<Piece>, dataSize: Long, large: Boolean): ByteArray {
        val durationMs = tracks.maxOf { it.duration * 1000 / it.timescale }
        val out = Out()
        out.box("ftyp") { ascii("isom"); i32(0x200); ascii("isomiso2avc1mp41") }
        out.box("moov") {
            full("mvhd") {
                i32(0); i32(0); i32(1000); i32(durationMs.toInt())
                i32(0x10000); i16(0x100); zeros(10); matrix(); zeros(24); i32(tracks.size + 1)
            }
            tracks.forEachIndexed { t, track -> track(t, track, pieces.filter { it.track == t }, large) }
        }
        if (large) { out.i32(1); out.ascii("mdat"); out.i64(dataSize + 16) } else { out.i32((dataSize + 8).toInt()); out.ascii("mdat") }
        return out.toByteArray()
    }

    private fun Out.track(index: Int, t: TrackReader, chunks: List<Piece>, large: Boolean) = box("trak") {
        val count = t.sizes.size
        val durationMs = (t.duration * 1000 / t.timescale).toInt()
        full("tkhd", flags = 3) {
            i32(0); i32(0); i32(index + 1); i32(0); i32(durationMs)
            zeros(8); i16(0); i16(0); i16(if (t.isVideo) 0 else 0x100); i16(0); write(t.geometry)
        }
        // Old players misread negative composition offsets, so shift them up and start later instead.
        val shift = -minOf(0, (0 until count).minOfOrNull { t.compositionOffsets[it] } ?: 0)
        val start = t.editStart + shift
        if (start > 0) box("edts") { full("elst") { i32(1); i32(durationMs); i32(start.toInt()); i32(0x10000) } }
        box("mdia") {
            if (t.duration <= 0xffffffffL) full("mdhd") { i32(0); i32(0); i32(t.timescale.toInt()); i32(t.duration.toInt()); i16(0x55c4); i16(0) }
            else full("mdhd", version = 1) { i64(0); i64(0); i32(t.timescale.toInt()); i64(t.duration); i16(0x55c4); i16(0) }
            write(t.handler.bytes())
            box("minf") {
                write(t.mediaHeader.bytes())
                write(t.dinf.bytes())
                box("stbl") {
                    write(t.stsd.bytes())
                    full("stts") { runs(count) { t.durations[it] } }
                    if ((0 until count).any { t.compositionOffsets[it] + shift != 0 }) full("ctts") { runs(count) { t.compositionOffsets[it] + shift } }
                    if (t.keyframes.size < count) full("stss") { i32(t.keyframes.size); for (i in 0 until t.keyframes.size) i32(t.keyframes[i] + 1) }
                    full("stsc") {
                        val changes = chunks.indices.filter { it == 0 || chunks[it].samples != chunks[it - 1].samples }
                        i32(changes.size)
                        changes.forEach { i32(it + 1); i32(chunks[it].samples); i32(1) }
                    }
                    full("stsz") { i32(0); i32(count); for (i in 0 until count) i32(t.sizes[i]) }
                    if (large) full("co64") { i32(chunks.size); chunks.forEach { i64(it.start) } }
                    else full("stco") { i32(chunks.size); chunks.forEach { i32(it.start.toInt()) } }
                }
            }
        }
    }

    private class Out : ByteArrayOutputStream() {
        fun i16(v: Int) { write(v ushr 8); write(v) }
        fun i32(v: Int) { i16(v ushr 16); i16(v) }
        fun i64(v: Long) { i32((v ushr 32).toInt()); i32(v.toInt()) }
        fun ascii(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
        fun zeros(n: Int) = write(ByteArray(n))
        fun matrix() = intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000).forEach { i32(it) }
        override fun write(b: ByteArray) = write(b, 0, b.size)

        fun box(type: String, content: Out.() -> Unit) {
            val start = count
            i32(0); ascii(type); content()
            val size = count - start
            for (i in 0..3) buf[start + i] = (size ushr (24 - 8 * i)).toByte()
        }

        fun full(type: String, version: Int = 0, flags: Int = 0, content: Out.() -> Unit) =
            box(type) { i32((version shl 24) or flags); content() }

        /** Run-length encoded (count, value) pairs. */
        fun runs(n: Int, value: (Int) -> Int) {
            val at = count
            i32(0)
            var entries = 0
            var i = 0
            while (i < n) {
                var j = i + 1
                while (j < n && value(j) == value(i)) j++
                i32(j - i); i32(value(i))
                entries++
                i = j
            }
            for (k in 0..3) buf[at + k] = (entries ushr (24 - 8 * k)).toByte()
        }
    }
}
