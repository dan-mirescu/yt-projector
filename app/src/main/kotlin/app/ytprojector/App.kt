package app.ytprojector

import android.app.Application
import app.ytprojector.core.PlaybackController
import app.ytprojector.core.PlaylistPlayer
import app.ytprojector.core.WebApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** Owns everything that must outlive the screen. */
class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val controller = PlaybackController()
    val webApp = WebApp(controller) { forward -> player.skip(forward) }
    val serverStatus = MutableStateFlow<ServerStatus>(ServerStatus.Starting)
    lateinit var ytDlp: YtDlp
        private set
    lateinit var lastVideo: LastVideoStore
        private set
    lateinit var loader: VideoLoader
        private set
    lateinit var player: PlaylistPlayer
        private set

    override fun onCreate() {
        super.onCreate()
        ytDlp = YtDlp(this)
        loader = VideoLoader(ytDlp, controller)
        lastVideo = LastVideoStore(this)
        val store = PlaylistStore(this)
        player = PlaylistPlayer(controller, scope, loader, store.load())
        scope.launch(Dispatchers.IO) {
            player.state.map { it.playlist }.distinctUntilChanged().drop(1).collect(store::save)
        }
    }
}

sealed interface ServerStatus {
    data object Starting : ServerStatus
    data class Running(val port: Int, val address: String?) : ServerStatus
    data class Failed(val reason: String) : ServerStatus
}
