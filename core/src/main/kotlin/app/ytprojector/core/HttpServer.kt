package app.ytprojector.core

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class HttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>, // lower-case names
    val form: Map<String, String>,
)

class HttpResponse internal constructor(
    private val out: OutputStream,
    private val headOnly: Boolean,
    private val keepAliveWanted: Boolean,
) {
    internal var started = false; private set
    internal var keepAlive = false; private set

    /**
     * Sends the headers and returns the body stream. Without a [length] the end of the body is marked by
     * closing the connection, which every browser understands (unlike chunked encoding on HTTP/1.0).
     */
    fun start(status: Int, contentType: String, length: Long?, headers: Map<String, String> = emptyMap()): OutputStream {
        check(!started)
        started = true
        keepAlive = keepAliveWanted && length != null
        val head = StringBuilder("HTTP/1.1 $status ${REASONS[status] ?: "Status"}\r\n")
        head.append("Content-Type: $contentType\r\n")
        if (length != null) head.append("Content-Length: $length\r\n")
        if ("Cache-Control" !in headers) head.append("Cache-Control: no-cache, no-store\r\n")
        headers.forEach { (k, v) -> head.append("$k: $v\r\n") }
        head.append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        return if (headOnly) object : OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {}
        } else out
    }

    fun send(status: Int, contentType: String, body: ByteArray, headers: Map<String, String> = emptyMap()) =
        start(status, contentType, body.size.toLong(), headers).write(body)

    fun text(status: Int, message: String) = send(status, "text/plain; charset=utf-8", message.toByteArray())

    val isHead get() = headOnly

    private companion object {
        val REASONS = mapOf(
            200 to "OK", 206 to "Partial Content", 400 to "Bad Request", 404 to "Not Found",
            405 to "Method Not Allowed", 416 to "Range Not Satisfiable", 500 to "Internal Server Error", 502 to "Bad Gateway",
        )
    }
}

/** A deliberately small HTTP/1.x server; old TVs need little, and streaming needs full control of the socket. */
class HttpServer(private val handler: (HttpRequest, HttpResponse) -> Unit) {
    private var serverSocket: ServerSocket? = null
    private val clients: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    private var pool: ThreadPoolExecutor? = null

    /** Binds the first free port from [ports] and returns it. */
    fun start(ports: Iterable<Int>): Int {
        check(serverSocket == null)
        var failure: IOException = BindException("no port given")
        for (port in ports) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(port))
            } catch (e: IOException) {
                socket.close()
                failure = e
                continue
            }
            serverSocket = socket
            val executor = ThreadPoolExecutor(0, 64, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
                Thread(r, "http").apply { isDaemon = true }
            }
            pool = executor
            Thread({ acceptLoop(socket, executor) }, "http-accept").apply { isDaemon = true }.start()
            return socket.localPort
        }
        throw failure
    }

    fun stop() {
        serverSocket?.close()
        serverSocket = null
        synchronized(clients) { clients.toList() }.forEach { runCatching { it.close() } }
        pool?.shutdownNow()
        pool = null
    }

    private fun acceptLoop(server: ServerSocket, executor: ThreadPoolExecutor) {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                if (server.isClosed) return
                Thread.sleep(100) // e.g. out of file descriptors
                continue
            }
            clients += socket
            try {
                executor.execute { socket.use { serve(it) }; clients -= socket }
            } catch (_: RejectedExecutionException) {
                runCatching { socket.close() }
                clients -= socket
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 20_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream(), 32 * 1024)
            while (true) {
                val request = try {
                    readRequest(input) ?: return
                } catch (_: IllegalArgumentException) {
                    HttpResponse(output, false, false).text(400, "Bad request")
                    output.flush()
                    return
                }
                val http11 = request.headers[VERSION] == "HTTP/1.1"
                val connection = request.headers["connection"].orEmpty().lowercase()
                val keepAlive = if (http11) "close" !in connection else "keep-alive" in connection
                val response = HttpResponse(output, request.method == "HEAD", keepAlive)
                try {
                    handler(request, response)
                    if (!response.started) response.text(404, "Not found")
                } catch (e: IOException) {
                    return // the client hung up, or the body can't be completed: drop the connection
                } catch (e: RuntimeException) {
                    if (response.started) return
                    response.text(500, "Internal error")
                }
                output.flush()
                if (!response.keepAlive) return
            }
        } catch (_: SocketTimeoutException) {
        } catch (_: IOException) {
        }
    }

    private fun readRequest(input: InputStream): HttpRequest? {
        val budget = intArrayOf(64 * 1024)
        var line = readLine(input, budget) ?: return null
        while (line.isEmpty()) line = readLine(input, budget) ?: return null
        val parts = line.split(' ')
        require(parts.size == 3)
        val headers = HashMap<String, String>()
        while (true) {
            val header = readLine(input, budget) ?: return null
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon > 0) headers[header.substring(0, colon).trim().lowercase()] = header.substring(colon + 1).trim()
        }
        headers[VERSION] = parts[2]
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        require(length in 0..64 * 1024)
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) return null
            read += n
        }
        // Some old browsers send absolute URLs.
        val target = parts[1].replace(Regex("^https?://[^/]+", RegexOption.IGNORE_CASE), "").ifEmpty { "/" }
        return HttpRequest(parts[0].uppercase(), target.substringBefore('?'), headers, parseForm(String(body)))
    }

    private fun readLine(input: InputStream, budget: IntArray): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            require(--budget[0] > 0)
            sb.append(c.toChar())
        }
    }

    private fun parseForm(body: String): Map<String, String> = body.split('&').filter { '=' in it }.associate {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    private companion object { const val VERSION = ":version" }
}
