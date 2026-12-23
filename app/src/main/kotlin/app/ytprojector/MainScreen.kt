package app.ytprojector

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.ytprojector.core.FullscreenStatus
import app.ytprojector.core.PlayerState
import app.ytprojector.core.PlaylistState
import app.ytprojector.core.StreamFormat
import app.ytprojector.core.VideoDetails
import coil.compose.AsyncImage
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.NumberFormat

private val Red = Color(0xFFC4302B)
private const val VIDEO_TAB = 0
private const val PLAYLIST_TAB = 1

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: MainViewModel) {
    val load by vm.load.collectAsStateWithLifecycle()
    val player by vm.controller.state.collectAsStateWithLifecycle()
    val server by vm.server.collectAsStateWithLifecycle()
    val ytDlp by vm.ytDlp.status.collectAsStateWithLifecycle()
    val playlist by vm.player.state.collectAsStateWithLifecycle()
    var showYtDlp by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(VIDEO_TAB) }
    val videoScroll = rememberScrollState()

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf<Job?>(null) }
    fun notify(text: String, action: String, onAction: () -> Unit) {
        message?.cancel() // show the latest at once instead of queueing
        message = scope.launch {
            // Leave time to notice a mistake before the chance to undo it goes away.
            val duration = if (action == "Undo") SnackbarDuration.Long else SnackbarDuration.Short
            if (snackbar.showSnackbar(text, action, duration = duration) == SnackbarResult.ActionPerformed) onAction()
        }
    }

    // A video shared from another app should be visible even if the playlist was open.
    LaunchedEffect(load.loading) { if (load.loading) tab = VIDEO_TAB }
    BackHandler(enabled = tab == PLAYLIST_TAB) { tab = VIDEO_TAB }

    val colors = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFFFFB4AB)) else lightColorScheme(primary = Red)
    MaterialTheme(colorScheme = colors) {
        Scaffold(
            topBar = {
                Column {
                    TopAppBar(
                        title = { Text("YT Projector") },
                        actions = { TextButton(onClick = { showYtDlp = true }) { Text("yt-dlp") } },
                    )
                    val count = playlist.playlist.items.size
                    PrimaryTabRow(selectedTabIndex = tab) {
                        Tab(tab == VIDEO_TAB, onClick = { tab = VIDEO_TAB }, text = { Text("Video") })
                        Tab(tab == PLAYLIST_TAB, onClick = { tab = PLAYLIST_TAB }, text = { Text(if (count > 0) "Playlist ($count)" else "Playlist") })
                    }
                }
            },
            bottomBar = { NowPlaying(player, playlist, vm) },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { padding ->
            if (tab == PLAYLIST_TAB) {
                PlaylistView(
                    playlist, player, Modifier.fillMaxSize().padding(padding),
                    onPlay = vm.player::play,
                    onMove = vm.player::move,
                    onRemove = { item -> vm.player.remove(item.id).let { undo -> notify("Removed “${item.title.take(40)}”", "Undo", undo) } },
                    onClear = { vm.player.clear().let { undo -> notify("Playlist cleared", "Undo", undo) } },
                )
                return@Scaffold
            }
            Column(
                Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()
                    .verticalScroll(videoScroll).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                TvAddress(server, player)
                UrlInput(load, vm)
                val busy = if (load.loading || ytDlp.version == null) ytDlp.busy else null
                if (load.loading || busy != null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(busy ?: "Reading video information… this can take up to a minute.", style = MaterialTheme.typography.bodySmall)
                }
                load.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                load.video?.let {
                    Video(it, load.format, vm, onEnqueue = {
                        vm.enqueue()
                        notify("Added to playlist", "View") { tab = PLAYLIST_TAB }
                    })
                }
            }
        }
        if (showYtDlp) YtDlpDialog(vm, ytDlp) { showYtDlp = false }
    }
}

@Composable
private fun TvAddress(server: ServerStatus, player: PlayerState) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                painterResource(R.drawable.ic_tv), null,
                tint = if (player.tvConnected) Color(0xFF43A047) else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(16.dp))
            Column {
                when (server) {
                    ServerStatus.Starting -> Text("Starting the server…")
                    is ServerStatus.Failed -> Text("Server error: ${server.reason}", color = MaterialTheme.colorScheme.error)
                    is ServerStatus.Running -> if (server.address == null) {
                        Text("Connect this phone to the same Wi-Fi as the TV")
                    } else {
                        Text(if (player.tvConnected) "TV connected" else "Open this in the TV's browser:", style = MaterialTheme.typography.bodySmall)
                        SelectionContainer {
                            Text("http://${server.address}:${server.port}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UrlInput(load: LoadState, vm: MainViewModel) {
    val focus = LocalFocusManager.current
    val submit = { focus.clearFocus(); vm.loadVideo() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = load.url,
            onValueChange = vm::setUrl,
            modifier = Modifier.weight(1f),
            label = { Text("YouTube URL") },
            singleLine = true,
            trailingIcon = if (load.url.isEmpty()) null else ({ TextButton(onClick = { vm.setUrl("") }) { Text("✕") } }),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { submit() }),
        )
        Spacer(Modifier.width(12.dp))
        Button(onClick = submit, enabled = load.url.isNotBlank() && !load.loading) { Text("Load") }
    }
}

@Composable
private fun Video(video: VideoDetails, format: StreamFormat?, vm: MainViewModel, onEnqueue: () -> Unit) {
    var expanded by rememberSaveable(video.id) { mutableStateOf(false) }
    val numbers = remember { NumberFormat.getIntegerInstance() }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        AsyncImage(
            model = video.thumbnailUrl,
            contentDescription = "Thumbnail",
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Text(video.title, style = MaterialTheme.typography.titleLarge)
        val facts = listOfNotNull(
            video.uploader,
            video.viewCount?.let { "${numbers.format(it)} views" },
            video.likeCount?.let { "${numbers.format(it)} likes" },
            if (video.isLive) "LIVE" else video.durationSec.takeIf { it > 0 }?.let(::clock),
        )
        Text(facts.joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (video.description.isNotBlank()) {
            Column(Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
                Text(
                    video.description, style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                )
                Text(if (expanded) "Show less" else "Show more", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (format != null) {
            QualityDropdown(video.formats, format, vm::selectFormat)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = vm::play, modifier = Modifier.weight(1f)) {
                    Icon(painterResource(R.drawable.ic_play), null)
                    Spacer(Modifier.width(8.dp))
                    Text("Play on TV", maxLines = 1)
                }
                OutlinedButton(onClick = onEnqueue, modifier = Modifier.weight(1f)) {
                    Icon(painterResource(R.drawable.ic_enqueue), null)
                    Spacer(Modifier.width(8.dp))
                    Text("Enqueue", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun QualityDropdown(formats: List<StreamFormat>, selected: StreamFormat, onSelect: (StreamFormat) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
            Text("Quality: ${selected.label}", Modifier.weight(1f))
            Text("▾")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            formats.forEach { format ->
                DropdownMenuItem(
                    text = { Text(format.label, fontWeight = if (format === selected) FontWeight.Bold else null) },
                    onClick = { onSelect(format); open = false },
                )
            }
        }
    }
}

@Composable
private fun NowPlaying(state: PlayerState, playlist: PlaylistState, vm: MainViewModel) {
    val controller = vm.controller
    val request = state.media?.request
    val active = request != null
    val on = active || state.pending != null // something is playing or on its way
    var dragging by remember(state.media?.id) { mutableStateOf<Float?>(null) }

    Card(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 8.dp),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AsyncImage(
                    model = request?.thumbnailUrl ?: state.pending?.thumbnailUrl, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.width(80.dp).height(45.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.outlineVariant),
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(request?.title ?: state.pending?.title ?: "Nothing playing", maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    val problem = state.error ?: "Press OK on the TV remote to start".takeIf { active && state.needsTvInput }
                        ?: "Press OK on the TV remote for full screen".takeIf { state.tvFullscreen == FullscreenStatus.WAITING }
                    Text(
                        problem ?: when {
                            state.pending != null -> "Loading…"
                            !state.tvConnected -> if (active) "Waiting for the TV to open the page" else "No TV connected"
                            !active -> "TV connected"
                            state.notice != null && state.position < 30 -> state.notice!!
                            state.ended -> "Finished"
                            !state.playing -> "Paused"
                            state.buffering -> if (request.audioSource != null && state.position < 1) "Preparing…" else "Buffering…"
                            else -> request.qualityLabel
                        },
                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                        color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = { controller.setFullscreen(!state.fullscreen) },
                    enabled = state.tvConnected && state.tvFullscreen != FullscreenStatus.UNSUPPORTED,
                ) {
                    Icon(
                        painterResource(if (state.fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen),
                        if (state.fullscreen) "Leave full screen on the TV" else "Full screen on the TV",
                    )
                }
            }
            val duration = state.duration.toFloat()
            val seekable = active && duration > 0 && !request.isLive
            val shown = dragging ?: state.position.toFloat()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(clock(shown.toDouble()), style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = if (seekable) shown.coerceIn(0f, duration) else 0f,
                    onValueChange = { dragging = it },
                    onValueChangeFinished = { dragging?.let { controller.seekTo(it.toDouble()) }; dragging = null },
                    valueRange = 0f..(if (seekable) duration else 1f),
                    enabled = seekable,
                    modifier = Modifier.weight(1f).height(32.dp).padding(horizontal = 8.dp),
                )
                Text(if (request?.isLive == true) "LIVE" else clock(state.duration), style = MaterialTheme.typography.labelSmall)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Control(R.drawable.ic_stop, "Stop", on) { controller.stop() }
                Control(R.drawable.ic_previous, "Previous in playlist", playlist.hasPrevious) { vm.player.previous() }
                JumpControl("−10", "Back 10 seconds", seekable) { controller.seekBy(-10.0) }
                val showPause = state.playing && state.error == null
                Control(
                    if (showPause) R.drawable.ic_pause else R.drawable.ic_play, if (showPause) "Pause" else "Play",
                    enabled = active || state.error != null || (!on && playlist.playlist.items.isNotEmpty()), size = 36,
                ) { vm.player.toggle() }
                JumpControl("+10", "Forward 10 seconds", seekable) { controller.seekBy(10.0) }
                Control(R.drawable.ic_next, "Next in playlist", playlist.hasNext) { vm.player.next() }
                Control(if (state.muted) R.drawable.ic_volume_off else R.drawable.ic_volume, if (state.muted) "Unmute" else "Mute", on) { controller.toggleMute() }
            }
        }
    }
}

/** Seven controls share the row, so each takes an equal part of it instead of a fixed 48 dp. */
@Composable
private fun RowScope.Control(@DrawableRes icon: Int, description: String, enabled: Boolean, size: Int = 24, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.weight(1f)) {
        Icon(painterResource(icon), description, Modifier.size(size.dp))
    }
}

@Composable
private fun RowScope.JumpControl(label: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.weight(1f).semantics { contentDescription = description }) {
        Text(label, style = MaterialTheme.typography.titleSmall, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
    }
}

@Composable
private fun YtDlpDialog(vm: MainViewModel, status: YtDlpStatus, onClose: () -> Unit) {
    var nightly by remember { mutableStateOf(vm.ytDlp.nightly) }
    var clients by remember { mutableStateOf(vm.ytDlp.playerClients) }
    val close = { vm.ytDlp.playerClients = clients; onClose() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text("yt-dlp") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Installed version: ${status.version ?: "–"}")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Use nightly builds", Modifier.weight(1f))
                    Switch(checked = nightly, onCheckedChange = { nightly = it; vm.ytDlp.nightly = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = vm::updateYtDlp, enabled = status.busy == null) { Text("Update now") }
                    if (status.busy != null) {
                        Spacer(Modifier.width(12.dp))
                        CircularProgressIndicator(Modifier.size(24.dp))
                    }
                }
                (status.busy ?: status.message)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(
                    value = clients, onValueChange = { clients = it }, singleLine = true,
                    label = { Text("YouTube clients") },
                    supportingText = { Text("Clear to restore the default") },
                )
            }
        },
        confirmButton = { TextButton(onClick = close) { Text("Done") } },
    )
}

internal fun clock(seconds: Double): String {
    val s = if (seconds.isFinite()) seconds.toLong() else 0
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
