package dev.genhome

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/** A short-lived, one-use setup endpoint. It is never opened until the user asks to pair. */
internal class PairingServer(private val context: Context) {
    @Volatile private var server: ServerSocket? = null
    @Volatile private var secret: String = ""
    @Volatile private var localHost: String = ""
    private val paired = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)

    @Synchronized fun start(): JSONObject {
        server?.let { if (!it.isClosed) return info(it.localPort) }
        val host = findLanAddress() ?: throw IllegalStateException("Önce TV'yi Wi-Fi veya Ethernet ağına bağla.")
        val socket = ServerSocket(0)
        socket.soTimeout = 180_000 // setup code automatically expires after three minutes
        server = socket
        localHost = host
        val bytes = ByteArray(24).also { SecureRandom().nextBytes(it) }
        secret = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        paired.set(false)
        stopped.set(false)
        context.getSharedPreferences("gen_home", Context.MODE_PRIVATE).edit().putBoolean("is_paired", false).apply()
        Thread({ serve(socket) }, "genhome-pairing").apply { isDaemon = true; start() }
        return info(socket.localPort)
    }

    private fun info(port: Int) = JSONObject()
        .put("ok", true)
        .put("host", localHost)
        .put("port", port)
        .put("deepLink", "genhome://pair?host=$localHost&port=$port&token=$secret")

    fun wasPaired() = paired.get()

    @Synchronized fun stop() {
        stopped.set(true)
        try { server?.close() } catch (_: Exception) { }
        server = null
    }

    private fun serve(listener: ServerSocket) {
        try {
            while (!stopped.get() && !paired.get() && !listener.isClosed) {
                val client = try { listener.accept() } catch (_: SocketTimeoutException) { break }
                client.use { socket -> handle(socket) }
            }
        } catch (_: Exception) { }
        finally { stop() }
    }

    private fun handle(socket: Socket) {
        socket.soTimeout = 5_000
        val input = BufferedInputStream(socket.getInputStream())
        val headers = StringBuilder()
        var state = 0
        while (headers.length < 8_192) {
            val b = input.read()
            if (b < 0) break
            headers.append(b.toChar())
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
        val request = headers.toString()
        val path = request.lineSequence().firstOrNull()?.split(" ")?.getOrNull(1).orEmpty()
        val supplied = path.substringAfter("token=", "").substringBefore("&").let {
            try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { "" }
        }
        val ok = path.startsWith("/pair") && supplied.isNotEmpty() && SecureRandomHolder.constantTimeEquals(supplied, secret) && !paired.get()
        if (ok) {
            paired.set(true)
            context.getSharedPreferences("gen_home", Context.MODE_PRIVATE).edit()
                .putBoolean("is_paired", true)
                .putString("paired_device_ip", socket.inetAddress?.hostAddress.orEmpty())
                .apply()
        }
        val body = if (ok) "{\"ok\":true}" else "{\"ok\":false}"
        val status = if (ok) "200 OK" else "403 Forbidden"
        val response = "HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${body.toByteArray().size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n$body"
        try { BufferedOutputStream(socket.getOutputStream()).apply { write(response.toByteArray(StandardCharsets.UTF_8)); flush() } } catch (_: Exception) { }
    }

    private fun findLanAddress(): String? {
        val interfaces = try { Collections.list(NetworkInterface.getNetworkInterfaces()) } catch (_: Exception) { emptyList() }
        val addresses = interfaces.filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan", true)) 0 else if (it.name.startsWith("eth", true)) 1 else 2 }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        return addresses.firstOrNull()?.hostAddress
    }
}

internal object PairingClient {
    fun connect(host: String, port: Int, token: String): Boolean {
        require(host.isNotBlank() && port in 1..65535 && token.isNotBlank()) { "QR eşleştirme bilgisi geçersiz." }
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, port), 4_000)
            socket.soTimeout = 4_000
            val safeToken = token.replace("\r", "").replace("\n", "")
            val request = "GET /pair?token=$safeToken HTTP/1.1\r\nHost: $host:$port\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply { write(request.toByteArray(StandardCharsets.UTF_8)); flush() }
            val response = BufferedInputStream(socket.getInputStream()).readBytes().toString(StandardCharsets.UTF_8)
            return response.startsWith("HTTP/1.1 200")
        }
    }
}

private object SecureRandomHolder {
    private val random = SecureRandom()
    fun constantTimeEquals(a: String, b: String): Boolean {
        val left = a.toByteArray(StandardCharsets.UTF_8)
        val right = b.toByteArray(StandardCharsets.UTF_8)
        return java.security.MessageDigest.isEqual(left, right)
    }
}
