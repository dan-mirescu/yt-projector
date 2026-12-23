package app.ytprojector.core

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Routes: the TV page, its API, and the media it plays. */
class WebApp(private val controller: PlaybackController, private val onSkip: (forward: Boolean) -> Unit = {}) {
    private val proxy = StreamProxy(controller::onProxyError, controller::onPrepared)
    private val server = HttpServer(::handle)

    fun start(ports: Iterable<Int>): Int = server.start(ports)
    fun stop() {
        server.stop()
        proxy.releaseMerge()
    }

    private fun handle(req: HttpRequest, res: HttpResponse) {
        val isPost = req.method == "POST"
        if (!isPost && req.method != "GET" && req.method != "HEAD") return res.text(405, "Method not allowed")
        when (req.path) {
            "/", "/index.html" -> asset(res, "index.html", "text/html; charset=utf-8")
            "/app.js" -> asset(res, "app.js", "application/javascript; charset=utf-8")
            "/style.css" -> asset(res, "style.css", "text/css; charset=utf-8")
            "/api/state" -> json(res, controller.state.value)
            "/api/events" -> events(res)
            "/api/sync" -> if (isPost) sync(req, res) else res.text(405, "Use POST")
            "/api/command" -> if (isPost) command(req, res) else res.text(405, "Use POST")
            else -> media(req, res)
        }
    }

    private fun asset(res: HttpResponse, name: String, type: String) =
        res.send(200, type, WebApp::class.java.getResourceAsStream("/web/$name")!!.use { it.readBytes() })

    private fun json(res: HttpResponse, state: PlayerState) =
        res.send(200, "application/json; charset=utf-8", toJson(state).toByteArray())

    private fun media(req: HttpRequest, res: HttpResponse) {
        val parts = req.path.trim('/').split('/')
        val media = controller.state.value.media
        if (parts[0] != "media" || parts.size < 3 || media == null || parts[1] != media.id.toString()) {
            return res.text(404, "Not found")
        }
        when (parts[2]) {
            "video" -> proxy.file(media, req, res)
            "index.m3u8" -> proxy.playlist(media, res)
            "seg" -> proxy.segment(media, parts.getOrElse(3) { "" }, req, res)
            "thumb.jpg" -> proxy.thumbnail(media, res)
            else -> res.text(404, "Not found")
        }
    }

    /** The TV says what it is doing and gets back what it should be doing. */
    private fun sync(req: HttpRequest, res: HttpResponse) {
        val f = req.form
        fun num(key: String) = f[key]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0
        fun flag(key: String) = f[key] == "1"
        controller.onReport(
            TvReport(
                clientId = f["client"].orEmpty(), supportsHls = flag("hls"),
                mediaId = f["media"]?.toLongOrNull() ?: 0, seekSeq = f["seek"]?.toLongOrNull() ?: -1,
                position = num("pos"), duration = num("dur"), buffering = flag("buf"),
                blocked = flag("blocked"), ended = flag("ended"), errorCode = num("err").toInt(),
                fullscreen = when (f["fs"]) {
                    "off" -> FullscreenStatus.OFF
                    "wait" -> FullscreenStatus.WAITING
                    "on" -> FullscreenStatus.ON
                    else -> FullscreenStatus.UNSUPPORTED
                },
            )
        )
        json(res, controller.state.value)
    }

    /** Keys pressed on the TV's own remote. */
    private fun command(req: HttpRequest, res: HttpResponse) {
        when (req.form["action"]) {
            "play" -> controller.play()
            "pause" -> controller.pause()
            "toggle" -> controller.toggle()
            "stop" -> controller.stop()
            "leaveFullscreen" -> controller.setFullscreen(false)
            "next" -> onSkip(true)
            "previous" -> onSkip(false)
            "seekBy" -> controller.seekBy(req.form["value"]?.toDoubleOrNull() ?: 0.0)
        }
        json(res, controller.state.value)
    }

    /** Server-sent events make commands instant; the page works without them by syncing every second. */
    private fun events(res: HttpResponse) {
        val out = res.start(200, "text/event-stream; charset=utf-8", null)
        if (res.isHead) return
        out.write((":" + " ".repeat(2048) + "\n\n").toByteArray()) // some old browsers buffer the first 2 KB
        var state = controller.state.value
        out.write("data: ${toJson(state)}\n\n".toByteArray())
        out.flush()
        while (!Thread.currentThread().isInterrupted) {
            val next = try {
                controller.awaitChange(state.rev, 5_000)
            } catch (_: InterruptedException) {
                return
            }
            out.write((if (next.rev != state.rev) "data: ${toJson(next)}\n\n" else ":\n\n").toByteArray())
            out.flush() // fails once the TV has gone, which ends this thread
            state = next
        }
    }

    private fun toJson(s: PlayerState): String = buildJsonObject {
        put("rev", s.rev)
        val media = s.media
        if (media?.request?.audioSource == null) proxy.releaseMerge()
        if (media == null) put("media", JsonNull) else putJsonObject("media") {
            put("id", media.id)
            put("title", media.request.title)
            put("live", media.request.isLive)
            // Empty while a merged stream is being prepared; the TV asks again.
            put("url", if (!proxy.isReady(media)) "" else "/media/${media.id}/" + if (media.request.kind == StreamKind.HLS) "index.m3u8" else "video")
            put("thumb", if (media.request.thumbnailUrl != null) "/media/${media.id}/thumb.jpg" else "")
        }
        put("pending", s.pending?.title ?: "")
        put("playing", s.playing)
        put("seekSeq", s.seekSeq)
        put("seekTo", s.seekTo)
        put("pos", s.position)
        put("volume", s.volume)
        put("muted", s.muted)
        put("fullscreen", s.fullscreen)
        put("error", s.error ?: "")
    }.toString()
}
