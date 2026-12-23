package app.ytprojector.core

import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Relays media through the phone. TVs can't fetch it themselves: the URLs are tied to the phone's IP
 * address and need modern TLS, which old TVs lack.
 */
class StreamProxy(
    private val onError: (mediaId: Long, message: String) -> Unit,
    /** A merged stream became playable, or could not be prepared. */
    private val onPrepared: (mediaId: Long, error: String?) -> Unit,
) {
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .connectionPool(ConnectionPool(MERGE_THREADS, 1, TimeUnit.MINUTES))
        // yt-dlp runs with --force-ipv4; stream URLs only work from the address that requested them.
        .dns(object : Dns {
            override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).sortedBy { it !is Inet4Address }
        })
        .build()

    private class HlsIndex(val mediaId: Long, val urls: ConcurrentHashMap<String, String> = ConcurrentHashMap())

    @Volatile private var hls = HlsIndex(-1)
    @Volatile private var thumb: Pair<String, ByteArray>? = null

    private class Merge(val mediaId: Long, val pool: ExecutorService) {
        val stream = CompletableFuture<MergedStream>()
    }

    private var merge: Merge? = null

    /**
     * Whether the TV may load this media yet. Merging needs a few seconds to read the indexes of both files;
     * asking starts that work, and the TV shows "Loading" meanwhile instead of risking its own timeout.
     */
    fun isReady(media: Media): Boolean {
        if (media.request.audioSource == null) return true
        val stream = mergeFor(media)?.stream ?: return false
        return stream.isDone && !stream.isCompletedExceptionally
    }

    @Synchronized
    private fun mergeFor(media: Media): Merge? {
        merge?.let {
            if (it.mediaId == media.id) return it
            if (it.mediaId > media.id) return null // a late request about a previous video; ids only grow
        }
        releaseMerge()
        val pool = Executors.newFixedThreadPool(MERGE_THREADS) { r -> Thread(r, "merge").apply { isDaemon = true } }
        return Merge(media.id, pool).also { m ->
            merge = m
            Thread({
                try {
                    m.stream.complete(MergedStream.open(listOf(media.request.source, media.request.audioSource!!), ::fetchRange, pool))
                    onPrepared(media.id, null)
                } catch (e: Exception) {
                    m.stream.completeExceptionally(e)
                    if (!pool.isShutdown) onPrepared(media.id, "Could not combine picture and sound: ${e.message}")
                }
            }, "merge-open").apply { isDaemon = true }.start()
        }
    }

    /** Frees the fragments held in memory and stops pending downloads. */
    @Synchronized
    fun releaseMerge() {
        merge?.pool?.shutdownNow()
        merge = null
    }

    private fun merged(media: Media, req: HttpRequest, res: HttpResponse) {
        val stream = try {
            mergeFor(media)!!.stream.get(60, TimeUnit.SECONDS)
        } catch (_: Exception) {
            return res.text(502, "Upstream error")
        }
        val size = stream.size
        val range = ByteRange.parse(req.headers["range"])
        val first = if (range == null) 0 else range.first ?: maxOf(0, size - range.last!!)
        val last = if (range?.first == null) size - 1 else minOf(range.last ?: Long.MAX_VALUE, size - 1)
        if (first >= size || first > last) {
            return res.send(416, "text/plain", ByteArray(0), mapOf("Content-Range" to "bytes */$size"))
        }
        try {
            if (!res.isHead) stream.prepare(first)
        } catch (e: IOException) {
            onError(media.id, "Could not load the stream: ${e.message}")
            return res.text(502, "Upstream error")
        }
        val headers = mutableMapOf("Accept-Ranges" to "bytes")
        if (range != null) headers["Content-Range"] = "bytes $first-$last/$size"
        val out = res.start(if (range != null) 206 else 200, media.request.mime, last - first + 1, headers)
        if (!res.isHead) stream.write(out, first, last)
    }

    private fun fetchRange(source: StreamSource, first: Long, last: Long): ByteArray {
        var attempt = 0
        while (true) {
            val url = source.url
            val failure = try {
                open(url, source.headers, "bytes=$first-$last").use {
                    if (it.code == 206) return it.body!!.bytes()
                    if (it.code in EXPIRED && !source.refreshFrom(url)) throw Refused("HTTP ${it.code}")
                    IOException("HTTP ${it.code}")
                }
            } catch (e: Refused) {
                throw e
            } catch (e: IOException) {
                e
            }
            if (Thread.currentThread().isInterrupted || ++attempt >= 4) throw failure
            try {
                Thread.sleep(300L * attempt)
            } catch (_: InterruptedException) {
                throw failure
            }
        }
    }

    private class Refused(message: String) : IOException(message)

    fun file(media: Media, req: HttpRequest, res: HttpResponse) {
        if (media.request.audioSource != null) return merged(media, req, res)
        val source = media.request.source
        relay(media, req, res, media.request.mime) { failed ->
            if (failed == null || source.refreshFrom(failed)) source.url else null
        }
    }

    fun playlist(media: Media, res: HttpResponse) {
        val text = try {
            loadPlaylist(media)
        } catch (e: IOException) {
            onError(media.id, "Could not load the stream: ${e.message}")
            return res.text(502, "Upstream error")
        }
        res.send(200, media.request.mime, text.toByteArray())
    }

    fun segment(media: Media, name: String, req: HttpRequest, res: HttpResponse) {
        val index = indexFor(media)
        if (index.urls[name] == null) runCatching { loadPlaylist(media) } // e.g. the app was restarted
        if (index.urls[name] == null) return res.text(404, "Unknown segment")
        val type = if (name.endsWith(".ts")) "video/mp2t" else "application/octet-stream"
        relay(media, req, res, type) { failed ->
            if (failed != null && index.urls[name] == failed) {
                // Segment URLs expire together with the playlist they came from.
                media.request.source.refreshFrom(media.request.source.url)
                runCatching { loadPlaylist(media) }
            }
            index.urls[name].takeIf { it != failed }
        }
    }

    fun thumbnail(media: Media, res: HttpResponse) {
        val url = media.request.thumbnailUrl ?: return res.text(404, "No thumbnail")
        val bytes = thumb?.takeIf { it.first == url }?.second ?: try {
            http.newCall(Request.Builder().url(url).build()).execute().use {
                if (!it.isSuccessful) return res.text(404, "No thumbnail")
                it.body!!.bytes()
            }.also { thumb = url to it }
        } catch (_: IOException) {
            return res.text(502, "Upstream error")
        }
        res.send(200, "image/jpeg", bytes)
    }

    @Synchronized
    private fun indexFor(media: Media): HlsIndex {
        if (hls.mediaId != media.id) hls = HlsIndex(media.id)
        return hls
    }

    /** Fetches the playlist and points every URI in it back at this server. */
    private fun loadPlaylist(media: Media): String {
        val source = media.request.source
        var url = source.url
        var response = open(url, source.headers, null)
        if (response.code in EXPIRED) {
            response.close()
            if (!source.refreshFrom(url)) throw IOException("HTTP ${response.code}")
            url = source.url
            response = open(url, source.headers, null)
        }
        val body = response.use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            it.body!!.string()
        }
        val index = indexFor(media)
        val base = URI(response.request.url.toString())
        // Numbering by media sequence keeps names stable when a live playlist moves on.
        var sequence = Regex("#EXT-X-MEDIA-SEQUENCE:(\\d+)").find(body)?.groupValues?.get(1)?.toLong() ?: 0L
        var attribute = 0
        if (index.urls.size > MAX_SEGMENTS) index.urls.clear()
        fun name(uri: String, name: String) = name.also { index.urls[it] = base.resolve(uri).toString() }
        return body.lineSequence().map { it.trim() }.joinToString("\n") { line ->
            when {
                line.isEmpty() -> line
                line.startsWith("#") -> URI_ATTRIBUTE.replace(line) { "URI=\"seg/${name(it.groupValues[1], "a${attribute++}.bin")}\"" }
                else -> "seg/" + name(line, "${sequence++}.ts")
            }
        }
    }

    private fun open(url: String, headers: Map<String, String>, range: String?): Response {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> if (!k.equals("Accept-Encoding", true) && !k.equals("Range", true)) builder.header(k, v) }
        if (range != null) builder.header("Range", range).header("Accept-Encoding", "identity")
        return http.newCall(builder.build()).execute()
    }

    /**
     * Streams a URL, resuming where it left off when the upstream connection breaks (it does whenever the
     * TV stays paused for a while). [nextUrl] gets the URL that was refused, or null for the first attempt.
     */
    private fun relay(media: Media, req: HttpRequest, res: HttpResponse, type: String, nextUrl: (failed: String?) -> String?) {
        val headers = media.request.source.let { s -> { s.headers } }
        val range = ByteRange.parse(req.headers["range"])
        var url = nextUrl(null) ?: return res.text(502, "No stream")

        fun openAt(spec: String): Response {
            var attempt = 0
            while (true) {
                val r = try {
                    open(url, headers(), spec)
                } catch (e: IOException) {
                    if (++attempt >= 3) throw e
                    Thread.sleep(500L * attempt)
                    continue
                }
                if (r.code !in EXPIRED) return r
                r.close()
                url = nextUrl(url) ?: throw IOException("HTTP ${r.code}")
            }
        }

        var upstream = try {
            openAt((range ?: ByteRange(0, null)).header())
        } catch (e: IOException) {
            onError(media.id, "Could not load the stream: ${e.message}")
            return res.text(502, "Upstream error")
        }
        try {
            if (upstream.code == 416) {
                val total = upstream.header("Content-Range") ?: "bytes */*"
                return res.send(416, "text/plain", ByteArray(0), mapOf("Content-Range" to total))
            }
            if (!upstream.isSuccessful) {
                onError(media.id, "The stream server answered HTTP ${upstream.code}")
                return res.text(502, "Upstream error")
            }

            val served = CONTENT_RANGE.find(upstream.header("Content-Range").orEmpty()).takeIf { upstream.code == 206 }
            val length = upstream.body!!.contentLength()
            var offset = served?.groupValues?.get(1)?.toLong() ?: 0L
            var remaining = length // -1 when unknown
            val out = if (served != null && range != null) {
                res.start(206, type, length.takeIf { it >= 0 }, mapOf("Accept-Ranges" to "bytes", "Content-Range" to served.value))
            } else {
                val ranges = if (served != null) mapOf("Accept-Ranges" to "bytes") else emptyMap()
                res.start(200, type, length.takeIf { it >= 0 }, ranges)
            }
            if (res.isHead) return

            val buffer = ByteArray(64 * 1024)
            var failures = 0
            while (remaining != 0L) {
                val n = try {
                    upstream.body!!.byteStream().read(buffer)
                } catch (e: IOException) {
                    -2
                }
                if (n > 0) {
                    out.write(buffer, 0, n) // an exception here means the TV hung up: let it propagate
                    offset += n
                    if (remaining > 0) remaining -= n
                    failures = 0
                } else {
                    if (n == -1 && remaining < 0) return
                    if (served == null || remaining < 0 || ++failures > 5) throw IOException("Upstream ended early")
                    upstream.close()
                    upstream = openAt("bytes=$offset-${offset + remaining - 1}")
                    if (upstream.code != 206) throw IOException("Cannot resume: HTTP ${upstream.code}")
                }
            }
        } finally {
            upstream.close()
        }
    }

    private companion object {
        val EXPIRED = setOf(403, 404, 410)
        val URI_ATTRIBUTE = Regex("URI=\"([^\"]+)\"")
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""")
        const val MAX_SEGMENTS = 50_000
        const val MERGE_THREADS = 12
    }
}

/** First byte and optional last byte; a null [first] asks for the final [last] bytes. */
internal data class ByteRange(val first: Long?, val last: Long?) {
    fun header() = "bytes=${first ?: ""}-${last ?: ""}"

    companion object {
        private val SINGLE = Regex("""bytes=(\d*)-(\d*)""")

        fun parse(header: String?): ByteRange? {
            val m = SINGLE.matchEntire(header?.replace(" ", "") ?: return null) ?: return null
            val range = ByteRange(m.groupValues[1].toLongOrNull(), m.groupValues[2].toLongOrNull())
            return range.takeIf { it.first != null || it.last != null }
        }
    }
}
