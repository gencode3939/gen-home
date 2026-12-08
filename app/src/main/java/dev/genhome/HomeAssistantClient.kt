package dev.genhome

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Minimal, user-configured Home Assistant REST adapter. Tokens are never returned to the UI. */
internal class HomeAssistantClient(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("gen_home_ha", Context.MODE_PRIVATE)

    @Synchronized fun connect(baseUrlInput: String, tokenInput: String): JSONObject {
        val baseUrl = normalizeUrl(baseUrlInput)
        val token = tokenInput.trim()
        require(token.isNotEmpty()) { "Home Assistant erişim anahtarını gir." }
        val response = request(baseUrl, token, "GET", "/api/")
        if (response.code !in 200..299) return error("Home Assistant bağlantısı başarısız (HTTP ${response.code}). Anahtarı ve adresi kontrol et.")
        val serverVersion = try { JSONObject(response.body).optString("message", "Home Assistant").replace("API running.", "Home Assistant") } catch (_: Exception) { "Home Assistant" }
        SecureTokenStore(appContext).save(token)
        prefs.edit().putString("base_url", baseUrl).apply()
        return JSONObject().put("ok", true).put("connected", true).put("baseUrl", baseUrl).put("server", serverVersion)
    }

    fun status(): JSONObject {
        val url = prefs.getString("base_url", "") ?: ""
        val hasToken = try { SecureTokenStore(appContext).load().isNotEmpty() } catch (_: Exception) { false }
        return JSONObject().put("connected", url.isNotBlank() && hasToken).put("baseUrl", url)
    }

    fun disconnect(): JSONObject {
        prefs.edit().remove("base_url").apply()
        SecureTokenStore(appContext).clear()
        return JSONObject().put("ok", true)
    }

    fun entities(): JSONObject {
        val (base, token) = credentials()
        val response = request(base, token, "GET", "/api/states")
        if (response.code !in 200..299) return error("Cihazlar alınamadı (HTTP ${response.code}). Bağlantı veya yetkiyi kontrol et.")
        val all = JSONArray(response.body)
        val supported = setOf("light", "switch", "input_boolean", "fan", "cover", "scene", "automation", "sensor", "binary_sensor", "climate", "lock", "button", "media_player")
        val result = JSONArray()
        for (i in 0 until all.length()) {
            val item = all.optJSONObject(i) ?: continue
            val entityId = item.optString("entity_id")
            val domain = entityId.substringBefore('.', "")
            if (domain !in supported) continue
            val attributes = item.optJSONObject("attributes") ?: JSONObject()
            val name = attributes.optString("friendly_name").ifBlank { entityId }
            val state = item.optString("state", "unknown")
            result.put(JSONObject()
                .put("entityId", entityId)
                .put("name", name)
                .put("domain", domain)
                .put("state", state)
                .put("unit", attributes.optString("unit_of_measurement"))
                .put("deviceClass", attributes.optString("device_class"))
                .put("icon", attributes.optString("icon"))
                .put("canToggle", isControllable(domain, state)))
        }
        return JSONObject().put("ok", true).put("entities", result)
    }

    fun control(entityId: String, turnOn: Boolean): JSONObject {
        val id = entityId.trim()
        require(id.matches(Regex("^[a-z_]+\\.[a-zA-Z0-9_]+$"))) { "Cihaz kimliği geçersiz." }
        val domain = id.substringBefore('.')
        val (service, allowed) = when (domain) {
            "light", "switch", "input_boolean", "fan" -> (if (turnOn) "turn_on" else "turn_off") to true
            "cover" -> (if (turnOn) "open_cover" else "close_cover") to true
            "scene" -> "turn_on" to turnOn
            "automation" -> (if (turnOn) "turn_on" else "turn_off") to true
            "button" -> "press" to turnOn
            "lock" -> (if (turnOn) "unlock" else "lock") to true
            else -> "" to false
        }
        require(allowed && service.isNotBlank()) { "Bu tür bir cihaz doğrudan açılıp kapatılamaz." }
        val (base, token) = credentials()
        val body = JSONObject().put("entity_id", id).toString()
        val response = request(base, token, "POST", "/api/services/$domain/$service", body)
        if (response.code !in 200..299) return error("Komut gönderilemedi (HTTP ${response.code}).")
        return JSONObject().put("ok", true).put("entityId", id).put("service", service)
    }

    private fun isControllable(domain: String, state: String): Boolean = when (domain) {
        "light", "switch", "input_boolean", "fan", "automation", "button" -> state != "unavailable" && state != "unknown"
        "cover" -> state !in setOf("unavailable", "unknown")
        "scene" -> true
        "lock" -> state !in setOf("unavailable", "unknown")
        else -> false
    }

    private fun credentials(): Pair<String, String> {
        val base = prefs.getString("base_url", "") ?: ""
        require(base.isNotBlank()) { "Önce Home Assistant bağlantısı ekle." }
        val token = SecureTokenStore(appContext).load()
        require(token.isNotBlank()) { "Kayıtlı Home Assistant anahtarı bulunamadı; yeniden bağlan." }
        return base to token
    }

    private fun normalizeUrl(input: String): String {
        val text = input.trim().trimEnd('/')
        val url = URL(text)
        require(url.protocol == "http" || url.protocol == "https") { "Adres http:// veya https:// ile başlamalı." }
        require(url.host.isNotBlank() && url.userInfo == null) { "Home Assistant adresi geçerli değil." }
        require(url.path.isEmpty() || url.path == "/") { "Home Assistant sunucu kök adresini gir; alt yol kullanma." }
        if (url.protocol == "http") require(isLocalHost(url.host)) { "HTTP adresleri yalnızca yerel ağda kabul edilir. Uzak sunucu için HTTPS kullan." }
        return "${url.protocol}://${url.authority}"
    }

    private fun isLocalHost(hostInput: String): Boolean {
        val host = hostInput.trim('[', ']').lowercase()
        if (host.contains(':')) return host == "::1" || host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80:")
        if (host == "localhost" || host.endsWith(".local") || host.endsWith(".lan") || host.endsWith(".home.arpa") || !host.contains('.')) return true
        val octets = host.split('.').mapNotNull { it.toIntOrNull() }
        if (octets.size != 4 || octets.any { it !in 0..255 }) return false
        return octets[0] == 10 || octets[0] == 127 || octets[0] == 169 && octets[1] == 254 ||
            octets[0] == 192 && octets[1] == 168 || octets[0] == 172 && octets[1] in 16..31
    }

    private data class HttpResult(val code: Int, val body: String)

    private fun request(base: String, token: String, method: String, path: String, body: String? = null): HttpResult {
        val connection = URL(base + path).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = method
            connection.connectTimeout = 4_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = connection.responseCode
            val stream = if (code in 200..399) connection.inputStream else connection.errorStream
            val response = stream?.use { input -> BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).readText() } ?: ""
            HttpResult(code, response.take(512_000))
        } finally { connection.disconnect() }
    }

    private fun error(message: String) = JSONObject().put("ok", false).put("message", message)
}

/** AES/GCM key remains non-exportable in Android Keystore; ciphertext is stored in app-private prefs. */
private class SecureTokenStore(private val context: Context) {
    private val alias = "genhome.homeassistant.token.v1"
    private val prefs = context.getSharedPreferences("gen_home_ha", Context.MODE_PRIVATE)

    fun save(token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(StandardCharsets.UTF_8))
        prefs.edit()
            .putString("ha_token_iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("ha_token_cipher", Base64.encodeToString(encrypted, Base64.NO_WRAP))
            .apply()
    }

    fun load(): String {
        val ivText = prefs.getString("ha_token_iv", null) ?: return ""
        val cipherText = prefs.getString("ha_token_cipher", null) ?: return ""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(ivText, Base64.NO_WRAP)))
        return String(cipher.doFinal(Base64.decode(cipherText, Base64.NO_WRAP)), StandardCharsets.UTF_8)
    }

    fun clear() {
        prefs.edit().remove("ha_token_iv").remove("ha_token_cipher").apply()
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance("AES", "AndroidKeyStore")
        generator.init(android.security.keystore.KeyGenParameterSpec.Builder(
            alias,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }
}
