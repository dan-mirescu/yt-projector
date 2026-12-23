package app.ytprojector.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import java.util.Locale

enum class StreamKind { MP4, HLS }

/** The sound that goes with a video-only stream. */
data class AudioTrack(val id: String, val url: String, val headers: Map<String, String>, val sizeBytes: Long?, val language: String?)

/** Something the TV can play with picture and sound; with [audio] set, the phone combines the two. */
data class StreamFormat(
    val id: String,
    val url: String,
    val kind: StreamKind,
    val headers: Map<String, String>,
    val ext: String,
    val height: Int,
    val fps: Int,
    val bitrateKbps: Double,
    val sizeBytes: Long?,
    val language: String?,
    val languagePreference: Int,
    val audio: AudioTrack? = null,
) {
    val mime: String
        get() = when {
            kind == StreamKind.HLS -> "application/vnd.apple.mpegurl"
            ext == "webm" -> "video/webm"
            else -> "video/mp4"
        }

    val label: String
        get() = buildList {
            add(if (height > 0) "${height}p" + (if (fps > 30) "$fps" else "") else "Default ($id)")
            add(if (kind == StreamKind.HLS) "HLS" else ext.uppercase(Locale.ROOT))
            language?.let { add(it) }
            if (sizeBytes != null) add("%.0f MB".format(Locale.ROOT, sizeBytes / 1e6))
            else if (bitrateKbps > 0) add("%.1f Mbps".format(Locale.ROOT, bitrateKbps / 1000))
        }.joinToString(" · ")
}

data class VideoDetails(
    val id: String,
    val pageUrl: String,
    val title: String,
    val description: String,
    val uploader: String?,
    val viewCount: Long?,
    val likeCount: Long?,
    val durationSec: Double,
    val thumbnailUrl: String?,
    val isLive: Boolean,
    /** Best quality first. */
    val formats: List<StreamFormat>,
    /** There are streams, though perhaps only in formats that old TVs can't decode. */
    val hasOtherStreams: Boolean = false,
) {
    /** Best stream the TV can play. An unknown TV ([tvSupportsHls] null) is given the benefit of the doubt. */
    fun bestFormat(tvSupportsHls: Boolean?): StreamFormat? =
        formats.firstOrNull { it.kind == StreamKind.MP4 || tvSupportsHls != false } ?: formats.firstOrNull()

    /** Like [bestFormat], but no larger than [maxHeight] when possible. */
    fun formatFor(maxHeight: Int?, tvSupportsHls: Boolean?): StreamFormat? {
        if (maxHeight == null) return bestFormat(tvSupportsHls)
        val fitting = copy(formats = formats.filter { it.height <= maxHeight })
        return fitting.bestFormat(tvSupportsHls) ?: formats.lastOrNull()
    }

    /** What to try, in order, when the TV fails to play [format]. */
    fun fallbacksFor(format: StreamFormat): List<StreamFormat> {
        val files = formats.filter { it.kind == StreamKind.MP4 && it.id != format.id && it.height <= format.height }
        return listOfNotNull(
            files.firstOrNull().takeIf { format.kind == StreamKind.HLS }, // same picture, simpler delivery
            files.firstOrNull { it.height <= 720 && it.fps <= 30 }, // many old decoders stop here
            files.firstOrNull { it.audio == null },
        ).distinct()
    }
}

/** Reads the output of `yt-dlp --dump-single-json`. */
object YtDlpParser {
    fun parse(output: String): VideoDetails {
        // Be tolerant of stray lines around the JSON document.
        val line = output.lineSequence().firstOrNull { it.startsWith("{") }
            ?: throw IllegalArgumentException("yt-dlp returned no video information")
        var root = Json.parseToJsonElement(line) as JsonObject
        (root["entries"] as? JsonArray)?.let { entries ->
            root = entries.firstOrNull { it is JsonObject } as? JsonObject
                ?: throw IllegalArgumentException("The playlist is empty")
        }

        val id = root.str("id") ?: ""
        val duration = root.num("duration") ?: 0.0
        // For a link straight to a video file there is no list; the only stream is the object itself.
        val streams = (root["formats"] as? JsonArray ?: listOf(root))
            .filterIsInstance<JsonObject>()
        val combined = streams.mapNotNull { parseFormat(it, duration) }
        val separate = if (root.bool("is_live") == true) emptyList() else merge(streams)
            // Merging takes a few seconds, so prefer a ready-made file of the same size.
            .filter { m -> combined.none { it.kind == StreamKind.MP4 && it.height == m.height } }
        val formats = (combined + separate)
            .sortedWith(
                compareByDescending<StreamFormat> { it.height }
                    .thenByDescending { it.fps }
                    .thenByDescending { it.languagePreference }
                    .thenBy { it.kind } // plain files before HLS: more TVs can play them
                    .thenByDescending { it.bitrateKbps }
            )
        return VideoDetails(
            id = id,
            pageUrl = root.str("webpage_url") ?: "",
            title = root.str("title") ?: id,
            description = root.str("description") ?: "",
            uploader = root.str("uploader") ?: root.str("channel"),
            viewCount = root.num("view_count")?.toLong(),
            likeCount = root.num("like_count")?.toLong(),
            durationSec = duration,
            // The JPEG variant always exists; `thumbnail` is often WebP, which old TVs can't show.
            thumbnailUrl = if (root.str("extractor_key").equals("youtube", ignoreCase = true))
                "https://i.ytimg.com/vi/$id/hqdefault.jpg" else root.str("thumbnail"),
            isLive = root.bool("is_live") ?: false,
            formats = formats,
            hasOtherStreams = streams.any { (it.str("vcodec") ?: "none") != "none" },
        )
    }

    /** Pairs each H.264 picture with the best AAC sound: the only codecs old TVs can be trusted to decode. */
    private fun merge(streams: List<JsonObject>): List<StreamFormat> {
        fun usable(f: JsonObject, ext: String) =
            f.str("url") != null && f.str("protocol") == "https" && f.str("ext") == ext && f.bool("has_drm") != true
        val sound = streams
            .filter { usable(it, "m4a") && it.str("vcodec") == "none" && it.str("acodec").orEmpty().startsWith("mp4a") }
            .maxWithOrNull(
                compareBy<JsonObject> { it.num("language_preference") ?: -1.0 } // the original rather than a dub
                    .thenBy { "drc" !in it.str("format_id").orEmpty() }
                    .thenBy { it.num("tbr") ?: 0.0 }
            ) ?: return emptyList()
        val audio = AudioTrack(sound.str("format_id")!!, sound.str("url")!!, headers(sound), size(sound), sound.str("language"))
        return streams
            .filter { usable(it, "mp4") && it.str("acodec") == "none" && it.str("vcodec").orEmpty().startsWith("avc") }
            .map { f ->
                StreamFormat(
                    id = "${f.str("format_id")}+${audio.id}", url = f.str("url")!!, kind = StreamKind.MP4, headers = headers(f),
                    ext = "mp4", height = height(f), fps = f.num("fps")?.toInt() ?: 0, bitrateKbps = f.num("tbr") ?: 0.0,
                    sizeBytes = size(f)?.let { it + (audio.sizeBytes ?: 0) }, language = audio.language,
                    languagePreference = sound.num("language_preference")?.toInt() ?: -1, audio = audio,
                )
            }
            .filter { it.height in 1..1080 }
            .sortedByDescending { it.bitrateKbps }.distinctBy { it.height to it.fps }
    }

    private fun size(f: JsonObject) = (f.num("filesize") ?: f.num("filesize_approx"))?.toLong()

    /** The "p" number: the short side, so that upright videos are labelled like on YouTube. */
    private fun height(f: JsonObject): Int {
        val height = f.num("height")?.toInt() ?: 0
        return minOf(height, f.num("width")?.toInt()?.takeIf { it > 0 } ?: height)
    }

    private fun headers(f: JsonObject) = (f["http_headers"] as? JsonObject).orEmpty()
        .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()

    private fun parseFormat(f: JsonObject, duration: Double): StreamFormat? {
        val url = f.str("url") ?: return null
        // "none" means the track is absent; a missing value only means yt-dlp could not tell.
        if (f.str("vcodec") == "none" || f.str("acodec") == "none") return null
        if (f.bool("has_drm") == true) return null
        val kind = when (f.str("protocol")) {
            "http", "https" -> StreamKind.MP4
            "m3u8", "m3u8_native" -> StreamKind.HLS
            else -> return null
        }
        val bitrate = f.num("tbr") ?: 0.0
        val size = f.num("filesize") ?: f.num("filesize_approx")
            ?: (bitrate * 125 * duration).takeIf { kind == StreamKind.MP4 && it > 0 }
        return StreamFormat(
            id = f.str("format_id") ?: url,
            url = url,
            kind = kind,
            headers = headers(f),
            ext = f.str("ext") ?: "mp4",
            height = height(f),
            fps = f.num("fps")?.toInt() ?: 0,
            bitrateKbps = bitrate,
            sizeBytes = size?.toLong().takeIf { kind == StreamKind.MP4 },
            language = f.str("language"),
            languagePreference = f.num("language_preference")?.toInt() ?: -1,
        )
    }

    private fun JsonObject.prim(key: String) = this[key] as? JsonPrimitive
    private fun JsonObject.str(key: String) = prim(key)?.contentOrNull
    private fun JsonObject.num(key: String) = prim(key)?.doubleOrNull
    private fun JsonObject.bool(key: String) = prim(key)?.booleanOrNull
}

object VideoUrl {
    private val withScheme = Regex("""https?://\S+""", RegexOption.IGNORE_CASE)
    private val bare = Regex("""(?:[\w-]+\.)?(?:youtube\.com|youtu\.be)/\S+""", RegexOption.IGNORE_CASE)

    /** Finds the link in typed, pasted or shared text ("Look at this: https://youtu.be/…"). */
    fun find(text: String): String? =
        withScheme.find(text)?.value ?: bare.find(text)?.value?.let { "https://$it" }
}
