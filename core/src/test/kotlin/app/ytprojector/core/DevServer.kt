package app.ytprojector.core

/**
 * Runs the TV page on a computer. Arguments are stream URLs (.m3u8, a file, or video+audio to merge); commands on stdin:
 * load N, play, pause, stop, seek S, vol V, mute, full 0|1, state
 */
fun main(args: Array<String>) {
    val controller = PlaybackController()
    println("Listening on ${WebApp(controller).start(8080..8090)}")
    fun request(url: String): MediaRequest {
        val kind = if (url.endsWith(".m3u8")) StreamKind.HLS else StreamKind.MP4
        return MediaRequest(
            "Test: ${url.substringAfterLast('/')}", null, 0.0, false, kind.name, kind,
            if (kind == StreamKind.HLS) "application/vnd.apple.mpegurl" else "video/mp4", StreamSource(url.substringBefore('+')),
            audioSource = url.substringAfter('+', "").ifEmpty { null }?.let { StreamSource(it) },
            fallback = args.firstOrNull { !it.endsWith(".m3u8") }?.takeIf { kind == StreamKind.HLS }?.let(::request),
        )
    }
    generateSequence(::readLine).forEach { line ->
        val (cmd, value) = (line.trim() + " ").split(' ')
        when (cmd) {
            "load" -> controller.load(request(args[value.toInt()]))
            "play" -> controller.play()
            "pause" -> controller.pause()
            "stop" -> controller.stop()
            "seek" -> controller.seekTo(value.toDouble())
            "vol" -> controller.setVolume(value.toInt())
            "full" -> controller.setFullscreen(value == "1")
            "mute" -> controller.toggleMute()
        }
        controller.checkTvTimeout()
        println(controller.state.value)
    }
}
