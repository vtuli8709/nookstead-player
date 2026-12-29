package com.vtuli8709.nookstead.core.bridge

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loopback HTTP bridge the browser extension posts captured streams to.
 *
 * Mirrors the desktop's `127.0.0.1:47615` listener: bound to loopback only,
 * CORS headers only for extension origins, JSON bodies capped at
 * [MAX_BODY_BYTES]. The desktop routes are kept identical so the same
 * extension code works against both.
 */
class StreamBridgeServer(
    private val port: Int = DEFAULT_PORT,
    private val appName: String = "Nookstead Player",
    private val appVersion: String = "",
    private val handler: Handler
) {
    interface Handler {
        /** How many live channels the app has, for GET /status. */
        fun savedCount(): Int

        /** Library summary for GET /library (url, title, category, health). */
        fun library(): List<JSONObject>

        /** Bring the app to the front (POST /focus). */
        fun focus()

        /** Save one captured stream; returns whether it was accepted. */
        fun addStream(stream: JSONObject): Boolean

        /** Save a batch; returns how many were added. */
        fun addStreams(streams: List<JSONObject>): Int
    }

    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null
    private var thread: Thread? = null

    /** Last time the extension talked to us, for a status chip. */
    @Volatile
    var lastSeenMillis: Long = 0L
        private set

    val isRunning: Boolean get() = running.get()

    /** The actual port, useful when started with port 0 in tests. */
    val boundPort: Int get() = serverSocket?.localPort ?: 0

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val socket = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            thread = Thread({ acceptLoop(socket) }, "nookstead-bridge").apply {
                isDaemon = true
                start()
            }
            true
        } catch (_: Exception) {
            running.set(false)
            false
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                break
            }
            try {
                handle(client)
            } catch (_: Exception) {
                // A broken request must never kill the bridge.
            } finally {
                try {
                    client.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = 5_000
        // Read raw bytes: Content-Length counts UTF-8 bytes, not chars. Using a
        // Reader here made bodies with non-ASCII titles (emoji, accents, CJK)
        // block until the socket timeout because read() waited for more chars.
        val input: InputStream = BufferedInputStream(client.getInputStream())
        val requestLine = readLineBytes(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')

        var contentLength = 0
        var origin = ""
        while (true) {
            val line = readLineBytes(input) ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            when (line.substring(0, colon).trim().lowercase()) {
                "content-length" -> contentLength = line.substring(colon + 1).trim().toIntOrNull() ?: 0
                "origin" -> origin = line.substring(colon + 1).trim()
            }
        }
        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            respond(client, 413, "Payload Too Large", "{\"ok\":false,\"error\":\"too large\"}", origin)
            return
        }
        val body = if (contentLength > 0) {
            val bytes = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(bytes, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            String(bytes, 0, read, Charsets.UTF_8)
        } else {
            ""
        }

        if (method == "OPTIONS") {
            respondRaw(
                client,
                "HTTP/1.1 204 No Content\r\n" +
                    "Access-Control-Allow-Origin: ${corsOrigin(origin)}\r\n" +
                    "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                    "Access-Control-Allow-Headers: Content-Type\r\n" +
                    "Vary: Origin\r\nConnection: close\r\n\r\n"
            )
            return
        }
        if (method == "GET" && path == "/ping") {
            respondRaw(
                client,
                "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 2\r\n" +
                    "Access-Control-Allow-Origin: ${corsOrigin(origin)}\r\n" +
                    "Vary: Origin\r\nConnection: close\r\n\r\nok"
            )
            return
        }

        // Everything else is for the extension. A bare GET is allowed: a web
        // page cannot read the response without our CORS header.
        val originOk = isExtensionOrigin(origin) || (method == "GET" && origin.isEmpty())
        if (!originOk) {
            respond(client, 403, "Forbidden", "{\"ok\":false}", origin)
            return
        }
        lastSeenMillis = System.currentTimeMillis()

        when {
            method == "GET" && path == "/status" -> respond(
                client, 200, "OK",
                JSONObject()
                    .put("ok", true)
                    .put("name", appName)
                    .put("version", appVersion)
                    .put("saved", handler.savedCount())
                    .put("lastSeen", lastSeenMillis)
                    .toString(),
                origin
            )
            method == "GET" && path == "/library" -> respond(
                client, 200, "OK",
                JSONObject()
                    .put("ok", true)
                    .put("streams", JSONArray(handler.library()))
                    .toString(),
                origin
            )
            method == "POST" && path == "/focus" -> {
                handler.focus()
                respond(client, 200, "OK", "{\"ok\":true}", origin)
            }
            method == "POST" && path == "/stream" -> {
                val json = parseOrNull(body)
                if (json == null) {
                    respond(client, 400, "Bad Request", "{\"ok\":false,\"error\":\"invalid json\"}", origin)
                } else {
                    val ok = handler.addStream(json)
                    respond(client, 200, "OK", JSONObject().put("ok", ok).toString(), origin)
                }
            }
            method == "POST" && path == "/streams" -> {
                val json = parseOrNull(body)
                val array = json?.optJSONArray("streams")
                if (array == null) {
                    respond(client, 400, "Bad Request", "{\"ok\":false,\"error\":\"invalid json\"}", origin)
                } else {
                    val streams = ArrayList<JSONObject>()
                    for (index in 0 until minOf(array.length(), MAX_BATCH)) {
                        array.optJSONObject(index)?.let { streams.add(it) }
                    }
                    val added = handler.addStreams(streams)
                    respond(client, 200, "OK", JSONObject().put("ok", true).put("added", added).toString(), origin)
                }
            }
            else -> respond(client, 404, "Not Found", "{\"ok\":false,\"error\":\"not found\"}", origin)
        }
    }

    /** Reads one CRLF/LF-terminated header line as UTF-8 without consuming the next line. */
    private fun readLineBytes(input: InputStream): String? {
        val out = java.io.ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (out.size() == 0) return null
                break
            }
            if (b == '\n'.code) break
            out.write(b)
        }
        val bytes = out.toByteArray()
        val end = if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) bytes.size - 1 else bytes.size
        return String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun respond(client: Socket, status: Int, reason: String, json: String, origin: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Access-Control-Allow-Origin: ${corsOrigin(origin)}\r\n" +
            "Vary: Origin\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Connection: close\r\n\r\n"
        client.getOutputStream().use { out ->
            out.write(headers.toByteArray(Charsets.UTF_8))
            out.write(bytes)
            out.flush()
        }
    }

    private fun respondRaw(client: Socket, text: String) {
        client.getOutputStream().use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    private fun corsOrigin(origin: String): String =
        if (isExtensionOrigin(origin)) origin else "null"

    private fun parseOrNull(text: String): JSONObject? = try {
        JSONObject(text)
    } catch (_: Exception) {
        null
    }

    companion object {
        const val DEFAULT_PORT = 47615
        private const val MAX_BODY_BYTES = 262_144
        private const val MAX_BATCH = 300
        private val EXT_ORIGIN_RE = Regex("^(chrome-extension|moz-extension|ms-browser-extension)://")

        fun isExtensionOrigin(origin: String): Boolean = EXT_ORIGIN_RE.containsMatchIn(origin)
    }
}
