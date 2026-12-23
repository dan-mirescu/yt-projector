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

/** A stream that carries both audio and video. */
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
    /** Video-only or audio-only streams exist, which this version can't use. */
    val hasSeparateStreams: Boolean = false,
) {
    /** Best stream the TV can play. An unknown TV ([tvSupportsHls] null) is given the benefit of the doubt. */
    fun bestFormat(tvSupportsHls: Boolean?): StreamFormat? =
        formats.firstOrNull { it.kind == StreamKind.MP4 || tvSupportsHls != false } ?: formats.firstOrNull()

    fun bestMp4(): StreamFormat? = formats.firstOrNull { it.kind == StreamKind.MP4 }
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
        val formats = (root["formats"] as? JsonArray ?: listOf(root))
            .mapNotNull { (it as? JsonObject)?.let { f -> parseFormat(f, duration) } }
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
            hasSeparateStreams = (root["formats"] as? JsonArray).orEmpty().any { f ->
                f is JsonObject && (f.str("vcodec") == "none") != (f.str("acodec") == "none")
            },
        )
    }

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
            headers = (f["http_headers"] as? JsonObject).orEmpty()
                .mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap(),
            ext = f.str("ext") ?: "mp4",
            height = f.num("height")?.toInt() ?: 0,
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
