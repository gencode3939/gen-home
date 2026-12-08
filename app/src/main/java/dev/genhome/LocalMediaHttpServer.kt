package dev.genhome

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** LAN-only SAF media server with seekable HTTP byte-range responses and PIN-issued bearer tokens. */
internal class LocalMediaHttpServer(private val context: Context, treeUri: Uri) {
    private val catalog = SafMediaCatalog(context, treeUri)
    private val running = AtomicBoolean(false)
    private val acceptedTokens = ConcurrentHashMap<String, String>()
    private val clients = Executors.newFixedThreadPool(4)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var joinPin: String = randomDigits()
    @Volatile private var pinExpiresAt = System.currentTimeMillis() + PIN_TTL_MS
    @Volatile private var failedPins = 0
    @Volatile private var pinLocked = false
    @Volatile private var hostAddress: String = ""

    data class ServerInfo(val host: String, val port: Int, val pin: String)

    @Synchronized fun start(): ServerInfo {
        listener?.let { if (!it.isClosed) return ServerInfo(hostAddress, it.localPort, joinPin) }
        hostAddress = LanAddress.primaryIpv4() ?: throw IllegalStateException("Önce bu cihazı Wi-Fi veya Ethernet ağına bağla.")
        joinPin = randomDigits()
        pinExpiresAt = System.currentTimeMillis() + PIN_TTL_MS
        failedPins = 0
        pinLocked = false
        acceptedTokens.clear()
        val socket = ServerSocket(0)
        socket.soTimeout = 1_000
        listener = socket
        running.set(true)
        Thread({ acceptLoop(socket) }, "genhome-media-http").apply { isDaemon = true; start() }
        return ServerInfo(hostAddress, socket.localPort, joinPin)
    }

    @Synchronized fun stop() {
        running.set(false)
        try { listener?.close() } catch (_: Exception) { }
        listener = null
        acceptedTokens.clear()
        activeSockets.forEach { try { it.close() } catch (_: Exception) { } }
        activeSockets.clear()
        try { clients.shutdownNow() } catch (_: Exception) { }
    }

    fun isRunning() = running.get()

    private fun acceptLoop(server: ServerSocket) {
        try {
            while (running.get() && !server.isClosed) {
                try {
                    val socket = server.accept()
                    if (!isLocalClient(socket)) {
                        socket.close()
                        continue
                    }
                    activeSockets.add(socket)
                    try {
                        clients.execute {
                            try { socket.use { handle(it) } }
                            finally { activeSockets.remove(socket) }
                        }
                    } catch (_: Exception) {
                        activeSockets.remove(socket)
                        try { socket.close() } catch (_: Exception) { }
                    }
                } catch (_: SocketTimeoutException) { }
            }
        } catch (_: Exception) { }
        finally { running.set(false) }
    }

    private fun isLocalClient(socket: Socket): Boolean {
        val address = socket.inetAddress
        return address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress
    }

    private data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    private fun readRequest(input: BufferedInputStream): Request? {
        val raw = ByteArrayOutputStream()
        var state = 0
        while (raw.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            raw.write(b)
            state = when {
                state == 0 && b == 13 -> 1
                state == 1 && b == 10 -> 2
                state == 2 && b == 13 -> 3
                state == 3 && b == 10 -> 4
                b == 13 -> 1
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null
        val headerText = raw.toByteArray().toString(StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val requestParts = lines.firstOrNull()?.split(' ') ?: return null
        if (requestParts.size < 2) return null
        val headers = HashMap<String, String>()
        lines.drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) return null
            read += n
        }
        return Request(requestParts[0].uppercase(), requestParts[1], headers, body)
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 20_000
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        val request = try { readRequest(input) } catch (_: Exception) { null } ?: return
        val path = request.path.substringBefore('?')
        val query = parseQuery(request.path.substringAfter('?', ""))
        when {
            path == "/api/health" && (request.method == "GET" || request.method == "HEAD") -> {
                json(output, 200, JSONObject().put("ok", true).put("name", "Gen Home Media").put("version", 1).toString(), request.method == "HEAD")
            }
            path == "/api/pair" && request.method == "POST" -> pair(request, output)
            path == "/api/library" && request.method == "GET" -> {
                if (!authorized(request)) json(output, 401, "{\"ok\":false,\"message\":\"Pair this TV first\"}")
                else json(output, 200, catalog.scanInfo().put("ok", true).toString())
            }
            path.startsWith("/stream/") && (request.method == "GET" || request.method == "HEAD") -> {
                if (!authorized(request)) json(output, 401, "{\"ok\":false,\"message\":\"Pair this TV first\"}")
                else stream(path.removePrefix("/stream/"), request, output)
            }
            else -> json(output, 404, "{\"ok\":false,\"message\":\"Not found\"}")
        }
    }

    private fun pair(request: Request, output: BufferedOutputStream) {
        val data = try { JSONObject(request.body.toString(StandardCharsets.UTF_8)) } catch (_: Exception) {
            json(output, 400, "{\"ok\":false,\"message\":\"Invalid request\"}")
            return
        }
        val pin = data.optString("pin")
        if (pinLocked || System.currentTimeMillis() > pinExpiresAt) {
            json(output, 410, "{\"ok\":false,\"message\":\"PIN expired; restart sharing on the tablet\"}")
            return
        }
        if (!MessageDigest.isEqual(pin.toByteArray(StandardCharsets.UTF_8), joinPin.toByteArray(StandardCharsets.UTF_8))) {
            failedPins++
            if (failedPins >= MAX_PIN_FAILURES) pinLocked = true
            json(output, 403, "{\"ok\":false,\"message\":\"PIN is not correct\"}")
            return
        }
        if (acceptedTokens.size >= MAX_PAIRED_CLIENTS) {
            json(output, 429, "{\"ok\":false,\"message\":\"Sharing session device limit reached\"}")
            return
        }
        val token = randomToken()
        acceptedTokens[token] = data.optString("clientName", "Gen Home TV").take(48)
        json(output, 200, JSONObject().put("ok", true).put("accessToken", token).put("server", "Gen Home Media").toString())
    }

    private fun authorized(request: Request): Boolean {
        val header = request.headers["authorization"]?.removePrefix("Bearer ").orEmpty()
        val queryToken = parseQuery(request.path.substringAfter('?', ""))["token"].orEmpty()
        val candidate = if (header.isNotBlank()) header else queryToken
        if (candidate.isBlank()) return false
        return acceptedTokens.keys.any { MessageDigest.isEqual(it.toByteArray(), candidate.toByteArray()) }
    }

    private fun stream(id: String, request: Request, output: BufferedOutputStream) {
        val file = catalog.find(id) ?: run { json(output, 404, "{\"ok\":false,\"message\":\"Media not found\"}"); return }
        val descriptor = try { context.contentResolver.openFileDescriptor(file.uri, "r") } catch (_: Exception) { null }
        if (descriptor == null) { json(output, 410, "{\"ok\":false,\"message\":\"Media permission is no longer available\"}"); return }
        descriptor.use { pfd ->
            val size = pfd.statSize
            val range = if (size >= 0) parseRange(request.headers["range"], size) else null
            if (size >= 0 && request.headers["range"] != null && range == null) {
                rawHeaders(output, "416 Range Not Satisfiable", mapOf("Content-Range" to "bytes */$size", "Content-Length" to "0"))
                return
            }
            val start = range?.first ?: 0L
            val end = range?.second ?: (size - 1)
            val count = if (size < 0) -1L else (end - start + 1).coerceAtLeast(0)
            val status = if (range != null) "206 Partial Content" else "200 OK"
            val headers = linkedMapOf(
                "Content-Type" to file.mimeType,
                "Accept-Ranges" to "bytes",
                "Connection" to "close",
                "Cache-Control" to "no-store",
                "X-Content-Type-Options" to "nosniff"
            )
            if (size >= 0) headers["Content-Length"] = count.toString()
            if (range != null) headers["Content-Range"] = "bytes $start-$end/$size"
            rawHeaders(output, status, headers)
            if (request.method == "HEAD" || count == 0L) return
            try {
                FileInputStream(pfd.fileDescriptor).use { stream ->
                    val channel = stream.channel
                    if (start > 0) channel.position(start)
                    val buffer = ByteArray(64 * 1024)
                    var remaining = count
                    while (running.get() && (remaining < 0 || remaining > 0)) {
                        val wanted = if (remaining < 0) buffer.size else minOf(buffer.size.toLong(), remaining).toInt()
                        val read = stream.read(buffer, 0, wanted)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        if (remaining > 0) remaining -= read
                    }
                    output.flush()
                }
            } catch (_: Exception) { }
        }
    }

    private fun parseRange(header: String?, size: Long): Pair<Long, Long>? {
        if (header == null) return null
        if (size <= 0 || !header.startsWith("bytes=") || header.contains(',')) return null
        val parts = header.removePrefix("bytes=").split('-', limit = 2)
        if (parts.size != 2) return null
        val first = parts[0].toLongOrNull()
        val last = parts[1].toLongOrNull()
        if (first == null) {
            val suffix = last ?: return null
            if (suffix <= 0) return null
            return (size - suffix.coerceAtMost(size)) to (size - 1)
        }
        if (first < 0 || first >= size) return null
        val end = (last ?: (size - 1)).coerceAtMost(size - 1)
        if (end < first) return null
        return first to end
    }

    private fun parseQuery(raw: String): Map<String, String> = raw.split('&').mapNotNull { part ->
        if (part.isBlank()) return@mapNotNull null
        val pieces = part.split('=', limit = 2)
        val key = try { URLDecoder.decode(pieces[0], "UTF-8") } catch (_: Exception) { return@mapNotNull null }
        val value = try { URLDecoder.decode(pieces.getOrElse(1) { "" }, "UTF-8") } catch (_: Exception) { "" }
        key to value
    }.toMap()

    private fun json(output: BufferedOutputStream, status: Int, body: String, headOnly: Boolean = false) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        rawHeaders(output, "$status ${reason(status)}", mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Content-Length" to bytes.size.toString(),
            "Cache-Control" to "no-store",
            "Connection" to "close"
        ))
        if (!headOnly) try { output.write(bytes); output.flush() } catch (_: Exception) { }
    }

    private fun rawHeaders(output: BufferedOutputStream, status: String, headers: Map<String, String>) {
        try {
            output.write("HTTP/1.1 $status\r\n".toByteArray(StandardCharsets.US_ASCII))
            headers.forEach { (name, value) -> output.write("$name: $value\r\n".toByteArray(StandardCharsets.US_ASCII)) }
            output.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
            output.flush()
        } catch (_: Exception) { }
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 410 -> "Gone"; 416 -> "Range Not Satisfiable"; 429 -> "Too Many Requests"; else -> "Error"
    }

    companion object {
        private const val MAX_HEADER_BYTES = 16 * 1024
        private const val MAX_BODY_BYTES = 8 * 1024
        private const val PIN_TTL_MS = 120_000L
        private const val MAX_PIN_FAILURES = 5
        private const val MAX_PAIRED_CLIENTS = 8

        private fun randomDigits(): String = (SecureRandom().nextInt(900_000) + 100_000).toString()
        private fun randomToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    }
}

internal object LanAddress {
    fun primaryIpv4(): String? {
        val interfaces = try { Collections.list(NetworkInterface.getNetworkInterfaces()) } catch (_: Exception) { emptyList() }
        return interfaces.filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan", true)) 0 else if (it.name.startsWith("eth", true)) 1 else 2 }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?.hostAddress
    }
}
