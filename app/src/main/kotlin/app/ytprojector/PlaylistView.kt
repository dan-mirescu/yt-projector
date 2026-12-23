package app.ytprojector

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ytprojector.core.PlayerState
import app.ytprojector.core.PlaylistItem
import app.ytprojector.core.PlaylistState
import coil.compose.AsyncImage
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

/** The whole playlist: tap to play, drag the handle to reorder, ✕ to remove. */
@Composable
fun PlaylistView(
    state: PlaylistState,
    player: PlayerState,
    modifier: Modifier,
    onPlay: (id: String) -> Unit,
    onMove: (id: String, toIndex: Int) -> Unit,
    onRemove: (PlaylistItem) -> Unit,
    onClear: () -> Unit,
) {
    val saved = state.playlist.items
    if (saved.isEmpty()) {
        Box(modifier.padding(32.dp), contentAlignment = Alignment.Center) {
            Text(
                "Your playlist is empty.\n\nLoad a video and press Enqueue to add it here.",
                textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    // While dragging, rows move in this copy; the playlist changes once, when the row is dropped.
    var items by remember(saved) { mutableStateOf(saved) }
    val listState = rememberLazyListState()
    val reorder = rememberReorderableLazyListState(listState) { from, to ->
        items = items.toMutableList().apply {
            val source = indexOfFirst { it.id == from.key }
            val target = indexOfFirst { it.id == to.key }
            if (source >= 0 && target >= 0) add(target, removeAt(source))
        }
    }

    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            val total = saved.sumOf { it.durationSec }
            Text(
                (if (saved.size == 1) "1 video" else "${saved.size} videos") + if (total > 0) " · ${clock(total)}" else "",
                Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onClear) { Text("Clear all") }
        }
        LazyColumn(Modifier.fillMaxSize(), listState, contentPadding = PaddingValues(bottom = 16.dp)) {
            itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                ReorderableItem(reorder, key = item.id) { dragging ->
                    PlaylistRow(
                        item, player, isPlaying = item.id == state.playingId, dragging = dragging,
                        handle = Modifier.draggableHandle(onDragStopped = {
                            val target = items.indexOfFirst { it.id == item.id }
                            if (target != saved.indexOfFirst { it.id == item.id }) onMove(item.id, target)
                        }),
                        // Dragging is impossible with a screen reader.
                        actions = listOfNotNull(
                            CustomAccessibilityAction("Move up") { onMove(item.id, index - 1); true }.takeIf { index > 0 },
                            CustomAccessibilityAction("Move down") { onMove(item.id, index + 1); true }.takeIf { index < items.size - 1 },
                        ),
                        onPlay = { onPlay(item.id) }, onRemove = { onRemove(item) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PlaylistRow(
    item: PlaylistItem,
    player: PlayerState,
    isPlaying: Boolean,
    dragging: Boolean,
    handle: Modifier,
    actions: List<CustomAccessibilityAction>,
    onPlay: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        color = if (isPlaying) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shadowElevation = if (dragging) 8.dp else 0.dp,
    ) {
        Row(
            Modifier.fillMaxWidth().clickable(onClickLabel = "Play", onClick = onPlay)
                .semantics { customActions = actions }.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(contentAlignment = Alignment.BottomEnd) {
                AsyncImage(
                    model = item.thumbnailUrl, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.width(96.dp).height(54.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.outlineVariant),
                )
                if (item.durationSec > 0) {
                    Text(
                        clock(item.durationSec), color = Color.White, style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(3.dp).background(Color.Black.copy(alpha = 0.75f), RoundedCornerShape(3.dp)).padding(horizontal = 4.dp),
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isPlaying) FontWeight.Bold else null,
                )
                val status = when {
                    !isPlaying -> null
                    player.error != null -> "Couldn't play"
                    player.pending != null -> "Loading…"
                    player.ended -> "Finished"
                    player.playing -> "Now playing"
                    else -> "Paused"
                }
                val details = listOfNotNull(status, item.uploader.takeIf { status == null }, item.maxHeight?.let { "up to ${it}p" })
                if (details.isNotEmpty()) {
                    Text(
                        details.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                        color = if (isPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onRemove) { Icon(painterResource(R.drawable.ic_close), "Remove from playlist", Modifier.size(20.dp)) }
            Box(handle.size(48.dp), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_drag), null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
