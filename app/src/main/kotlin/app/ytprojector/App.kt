package app.ytprojector

import android.app.Application
import app.ytprojector.core.PlaybackController
import app.ytprojector.core.WebApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow

/** Owns everything that must outlive the screen. */
class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val controller = PlaybackController()
    val webApp = WebApp(controller)
    val serverStatus = MutableStateFlow<ServerStatus>(ServerStatus.Starting)
    lateinit var ytDlp: YtDlp
        private set

    override fun onCreate() {
        super.onCreate()
        ytDlp = YtDlp(this)
    }
}

sealed interface ServerStatus {
    data object Starting : ServerStatus
    data class Running(val port: Int, val address: String?) : ServerStatus
    data class Failed(val reason: String) : ServerStatus
}
