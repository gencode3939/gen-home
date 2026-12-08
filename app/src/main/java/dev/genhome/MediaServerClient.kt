package dev.genhome

import android.content.Context
import android.net.wifi.WifiManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class MediaServerClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("gen_home_media_client", Context.MODE_PRIVATE)

    fun discover(): JSONArray = MediaServerDiscovery(context).discover()

    fun pair(host: String, port: Int, pin: String): JSONObject {
        validateLocalEndpoint(host, port)
        require(pin.matches(Regex("^[0-9]{6}$"))) { "Tablette görünen altı haneli PIN'i gir." }
        val health = request(host, port, "GET", "/api/health")
        if (health.code != 200) return failure("Bu adreste Gen Home medya sunucusu bulunamadı.")
        val body = JSONObject().put("pin", pin).put("clientName", android.os.Build.MODEL ?: "Gen Home TV").toString()
        val response = request(host, port, "POST", "/api/pair", body = body)
        if (response.code != 200) {
            val message = try { JSONObject(response.body).optString("message") } catch (_: Exception) { "Eşleştirme reddedildi. PIN'i ve süreyi kontrol et." }
            return failure(message)
        }
        val token = JSONObject(response.body).optString("accessToken")
        require(token.length >= 32) { "Sunucudan güvenli oturum anahtarı alınamadı." }
        MediaTokenStore(context).save(token)
        prefs.edit().putString("host", host).putInt("port", port).apply()
        return JSONObject().put("ok", true).put("host", host).put("port", port)
    }

    fun status(): JSONObject {
        val host = prefs.getString("host", "") ?: ""
        val port = prefs.getInt("port", 0)
        val hasToken = try { MediaTokenStore(context).load().isNotBlank() } catch (_: Exception) { false }
        return JSONObject().put("connected", host.isNotBlank() && port in 1..65535 && hasToken).put("host", host).put("port", port)
    }

    fun library(): JSONObject {
        val (host, port, token) = credentials()
        val result = request(host, port, "GET", "/api/library", token = token)
        if (result.code == 401 || result.code == 403) {
            disconnect()
            return failure("Sunucu oturumu sona erdi. TV'de yeniden keşfedip PIN ile eşleştir.").put("disconnected", true)
        }
        if (result.code != 200) return failure("Medya listesi alınamadı. Sunucu çalışıyor mu? (HTTP ${result.code})")
        return try { JSONObject(result.body).put("ok", true) } catch (_: Exception) { failure("Sunucudan geçersiz medya listesi döndü.") }
    }

    fun media(id: String): JSONObject {
        require(id.matches(Regex("^[a-f0-9]{24}$"))) { "Medya kimliği geçersiz." }
        val (host, port, token) = credentials()
        val library = library()
        val items = library.optJSONArray("items") ?: JSONArray()
        for (index in 0 until items.length()) {
            val file = items.optJSONObject(index) ?: continue
            if (file.optString("id") == id) {
                return JSONObject().put("ok", true)
                    .put("name", file.optString("name"))
                    .put("mimeType", file.optString("mimeType"))
                    .put("url", "http://$host:$port/stream/$id")
                    .put("token", token)
            }
        }
        return failure("Bu dosya artık paylaşılan klasörde yok.")
    }

    fun disconnect(): JSONObject {
        prefs.edit().remove("host").remove("port").apply()
        MediaTokenStore(context).clear()
        return JSONObject().put("ok", true)
    }

    private fun credentials(): Triple<String, Int, String> {
        val state = status()
        require(state.optBoolean("connected")) { "Önce bir Gen Home medya sunucusu eşleştir." }
        return Triple(state.getString("host"), state.getInt("port"), MediaTokenStore(context).load())
    }

    private data class HttpResult(val code: Int, val body: String)

    private fun request(host: String, port: Int, method: String, path: String, token: String? = null, body: String? = null): HttpResult {
        val connection = URL("http://$host:$port$path").openConnection() as HttpURLConnection
        return try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 3_500
            connection.readTimeout = 6_000
            connection.requestMethod = method
            connection.setRequestProperty("Accept", "application/json")
            if (!token.isNullOrBlank()) connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = connection.responseCode
            val input = if (code in 200..399) connection.inputStream else connection.errorStream
            val text = input?.use { it.readBytes().toString(StandardCharsets.UTF_8).take(MAX_RESPONSE_CHARS) } ?: ""
            HttpResult(code, text)
        } finally { connection.disconnect() }
    }

    private fun validateLocalEndpoint(host: String, port: Int) {
        require(port in 1..65535) { "Sunucu portu geçersiz." }
        val address = InetAddress.getByName(host)
        require(address.isLoopbackAddress || address.isSiteLocalAddress || address.isLinkLocalAddress) {
            "Medya sunucusu yalnızca yerel ağ adreslerinde kullanılabilir."
        }
    }

    private fun failure(message: String) = JSONObject().put("ok", false).put("message", message)

    companion object { private const val MAX_RESPONSE_CHARS = 1_000_000 }
}

private class MediaTokenStore(context: Context) {
    private val prefs = context.getSharedPreferences("gen_home_media_client", Context.MODE_PRIVATE)
    private val alias = "genhome.media.server.token.v1"

    fun save(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey())
        val encrypted = cipher.doFinal(value.toByteArray(StandardCharsets.UTF_8))
        prefs.edit().putString("token_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("token_cipher", Base64.encodeToString(encrypted, Base64.NO_WRAP)).apply()
    }

    fun load(): String {
        val iv = prefs.getString("token_iv", null) ?: return ""
        val data = prefs.getString("token_cipher", null) ?: return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, encryptionKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), StandardCharsets.UTF_8)
    }

    fun clear() {
        prefs.edit().remove("token_iv").remove("token_cipher").apply()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun encryptionKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(android.security.keystore.KeyGenParameterSpec.Builder(
            alias, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .build())
        return generator.generateKey()
    }
}

private class MediaServerDiscovery(private val context: Context) {
    fun discover(): JSONArray {
        val manager = context.getSystemService(NsdManager::class.java) ?: return JSONArray()
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
        val lock = try { wifi?.createMulticastLock("genhome-nsd")?.apply { setReferenceCounted(false); acquire() } } catch (_: Exception) { null }
        val results = ConcurrentHashMap<String, JSONObject>()
        val done = CountDownLatch(1)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { done.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) { done.countDown() }
            override fun onDiscoveryStopped(serviceType: String) { done.countDown() }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) { }
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("genhome-media", ignoreCase = true)) return
                try {
                    manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { }
                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val host = resolved.host?.hostAddress ?: return
                            val port = resolved.port
                            if (port !in 1..65535) return
                            results["$host:$port"] = JSONObject().put("host", host).put("port", port)
                                .put("name", resolved.serviceName ?: "Gen Home Media")
                        }
                    })
                } catch (_: Exception) { }
            }
        }
        try {
            manager.discoverServices(MediaShareService.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            done.await(2_400, TimeUnit.MILLISECONDS)
            try { manager.stopServiceDiscovery(listener) } catch (_: Exception) { }
        } catch (_: Exception) { }
        finally { try { if (lock?.isHeld == true) lock.release() } catch (_: Exception) { } }
        return JSONArray().apply { results.values.sortedBy { it.optString("name") }.forEach { put(it) } }
    }
}
