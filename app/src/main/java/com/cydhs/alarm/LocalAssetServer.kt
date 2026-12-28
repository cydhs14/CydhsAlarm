package com.cydhs.alarm

import android.content.res.AssetManager
import android.util.Log
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class LocalAssetServer(
    private val assets: AssetManager,
    preferredPort: Int = 18765
) {
    companion object {
        private const val TAG = "LocalAssetServer"
    }

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    @Volatile
    var port: Int = preferredPort
        private set

    fun start(): Int {
        if (running.get()) return port
        val loopback = InetAddress.getByName("127.0.0.1")
        serverSocket = try {
            ServerSocket(port, 32, loopback)
        } catch (e: Exception) {
            Log.w(TAG, "Port $port busy, falling back to ephemeral port", e)
            ServerSocket(0, 32, loopback)
        }
        port = serverSocket!!.localPort
        running.set(true)

        val acceptThread = Thread({
            while (running.get()) {
                try {
                    val client = serverSocket?.accept() ?: break
                    executor.execute { handleClient(client) }
                } catch (e: Exception) {
                    if (running.get()) {
                        Log.w(TAG, "Accept error: ${e.message}")
                    }
                }
            }
        }, "CydhsAssetServerAccept")
        acceptThread.isDaemon = true
        acceptThread.start()
        return port
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        executor.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 5000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.ROOT)
                var rawPath = parts[1].substringBefore("?")
                rawPath = URLDecoder.decode(rawPath, "UTF-8")

                // Drain headers
                var line = reader.readLine()
                while (!line.isNullOrEmpty()) {
                    line = reader.readLine()
                }

                val out = BufferedOutputStream(s.getOutputStream())
                if (method == "OPTIONS") {
                    writeResponse(out, "204 No Content", "text/plain", ByteArray(0), true)
                    return
                }
                if (method != "GET" && method != "HEAD") {
                    writeResponse(out, "405 Method Not Allowed", "text/plain", "Method Not Allowed".toByteArray(), false)
                    return
                }

                if (rawPath == "/" || rawPath.isEmpty()) {
                    rawPath = "/sentinel_alarm.html"
                }

                // Sanitize path traversal
                val clean = rawPath.removePrefix("/").replace("\\", "/")
                if (clean.contains("..") || clean.startsWith("/")) {
                    writeResponse(out, "403 Forbidden", "text/plain", "Forbidden".toByteArray(), false)
                    return
                }

                val bytes = try {
                    assets.open(clean).use { it.readBytes() }
                } catch (_: Exception) {
                    writeResponse(out, "404 Not Found", "text/plain; charset=utf-8", "Asset not found: $clean".toByteArray(), false)
                    return
                }

                val contentType = guessMime(clean)
                writeResponse(
                    out,
                    "200 OK",
                    contentType,
                    if (method == "HEAD") ByteArray(0) else bytes,
                    true,
                    contentLengthOverride = bytes.size
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun writeResponse(
        out: BufferedOutputStream,
        status: String,
        contentType: String,
        body: ByteArray,
        cors: Boolean,
        contentLengthOverride: Int = body.size
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(contentLengthOverride).append("\r\n")
        sb.append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
        sb.append("Connection: close\r\n")
        if (cors) {
            sb.append("Access-Control-Allow-Origin: http://127.0.0.1:").append(port).append("\r\n")
            sb.append("Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    private fun guessMime(path: String): String {
        val lower = path.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".html") || lower.endsWith(".htm") -> "text/html; charset=utf-8"
            lower.endsWith(".js") || lower.endsWith(".mjs") -> "application/javascript; charset=utf-8"
            lower.endsWith(".css") -> "text/css; charset=utf-8"
            lower.endsWith(".json") -> "application/json; charset=utf-8"
            lower.endsWith(".svg") -> "image/svg+xml"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".wav") -> "audio/wav"
            lower.endsWith(".ogg") -> "audio/ogg"
            lower.endsWith(".flac") -> "audio/flac"
            lower.endsWith(".m4a") -> "audio/mp4"
            else -> "application/octet-stream"
        }
    }
}
