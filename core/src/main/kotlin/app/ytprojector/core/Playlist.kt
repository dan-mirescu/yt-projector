package app.ytprojector.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.UUID

/** Holds what the list shows. Stream links are not kept: they expire within hours. */
data class PlaylistItem(
    val pageUrl: String,
    val title: String,
    val thumbnailUrl: String?,
    val uploader: String?,
    val durationSec: Double,
    /** The quality picked when it was added; null for the best available. */
    val maxHeight: Int?,
    /** Tells apart two entries of the same video. */
    val id: String = UUID.randomUUID().toString(),
)

/**
 * An immutable playlist. [currentId] marks the place in it: the item played most recently. It stays put while
 * a video from outside the list plays, so the list can continue afterwards.
 */
data class Playlist(val items: List<PlaylistItem> = emptyList(), val currentId: String? = null) {
    private val currentIndex get() = items.indexOfFirst { it.id == currentId }
    val current: PlaylistItem? get() = items.getOrNull(currentIndex)
    /** The first item when nothing has been played yet. */
    val next: PlaylistItem? get() = items.getOrNull(currentIndex + 1)
    val previous: PlaylistItem? get() = items.getOrNull(currentIndex - 1)

    fun remove(id: String): Playlist {
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return this
        // Step back when the current item goes, so that "next" is still the one that followed it.
        val current = if (id == currentId) items.getOrNull(index - 1)?.id else currentId
        return Playlist(items - items[index], current)
    }

    fun insert(index: Int, item: PlaylistItem) =
        copy(items = items.toMutableList().apply { add(index.coerceIn(0, size), item) })

    fun move(id: String, toIndex: Int): Playlist {
        val item = items.firstOrNull { it.id == id } ?: return this
        return copy(items = items - item).insert(toIndex, item)
    }

    fun toJson(): String = buildJsonObject {
        put("current", currentId)
        putJsonArray("items") {
            items.forEach {
                addJsonObject {
                    put("id", it.id)
                    put("url", it.pageUrl)
                    put("title", it.title)
                    put("thumbnail", it.thumbnailUrl)
                    put("uploader", it.uploader)
                    put("duration", it.durationSec)
                    put("maxHeight", it.maxHeight)
                }
            }
        }
    }.toString()

    companion object {
        fun fromJson(text: String): Playlist {
            val root = Json.parseToJsonElement(text).jsonObject
            fun JsonObject.prim(key: String) = this[key] as? JsonPrimitive
            val items = root.getValue("items").jsonArray.mapNotNull { element ->
                val o = element.jsonObject
                PlaylistItem(
                    pageUrl = o.prim("url")?.contentOrNull ?: return@mapNotNull null,
                    title = o.prim("title")?.contentOrNull ?: "",
                    thumbnailUrl = o.prim("thumbnail")?.contentOrNull,
                    uploader = o.prim("uploader")?.contentOrNull,
                    durationSec = o.prim("duration")?.doubleOrNull ?: 0.0,
                    maxHeight = o.prim("maxHeight")?.intOrNull,
                    id = o.prim("id")?.contentOrNull ?: UUID.randomUUID().toString(),
                )
            }
            return Playlist(items, root.prim("current")?.contentOrNull)
        }
    }
}
