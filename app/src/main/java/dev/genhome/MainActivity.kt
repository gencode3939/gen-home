package dev.genhome

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceResponse
import androidx.webkit.WebViewAssetLoader
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private val assetLoader by lazy {
        WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
    }
    private val prefs by lazy { getSharedPreferences("gen_home", MODE_PRIVATE) }
    private val homeAssistant by lazy { HomeAssistantClient(this) }
    private val mediaClient by lazy { MediaServerClient(this) }
    private var pairingServer: PairingServer? = null
    private val folderRequest = 4201

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS, WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        window.statusBarColor = android.graphics.Color.rgb(10, 12, 18)
        window.navigationBarColor = android.graphics.Color.rgb(10, 12, 18)
        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(10, 12, 18))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            isFocusable = true
            isFocusableInTouchMode = true
            addJavascriptInterface(GenHomeBridge(), "GenHome")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: android.webkit.ConsoleMessage): Boolean {
                    android.util.Log.e("GenHomeWeb", "${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    return request?.url?.let { assetLoader.shouldInterceptRequest(it) }
                        ?: super.shouldInterceptRequest(view, request)
                }
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = !(url?.startsWith(APP_ASSET_BASE) ?: false)
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = !(request?.url?.toString()?.startsWith(APP_ASSET_BASE) ?: false)
                override fun onPageFinished(view: WebView?, url: String?) {
                    view?.evaluateJavascript("window.dispatchEvent(new Event('genhome:native-ready'))", null)
                    if (formFactor() == "tv") view?.evaluateJavascript("setTimeout(()=>document.querySelector('.tv-home-app, .tv-dock button')?.focus({preventScroll:true}),600)", null)
                }
            }
            loadUrl(APP_START_URL)
        }
        setContentView(webView)
        if (intent?.data?.scheme == "genhome") webView.postDelayed({ webView.evaluateJavascript("window.dispatchEvent(new Event('genhome:pair-incoming'))", null) }, 900)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.data?.scheme == "genhome") {
            webView.post { webView.evaluateJavascript("window.dispatchEvent(new Event('genhome:pair-incoming'))", null) }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != folderRequest || resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val flags = data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: SecurityException) { }
        prefs.edit().putString("media_tree_uri", uri.toString()).apply()
        webView.evaluateJavascript("window.dispatchEvent(new CustomEvent('genhome:folder-selected',{detail:${JSONObject.quote(uri.toString())}}))", null)
    }

    override fun onDestroy() {
        pairingServer?.stop()
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("GenHome")
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val APP_ASSET_BASE = "https://appassets.androidplatform.net/assets/"
        private const val APP_START_URL = "https://appassets.androidplatform.net/assets/index.html"
    }

    private fun formFactor(): String {
        return when (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) {
            Configuration.UI_MODE_TYPE_TELEVISION -> "tv"
            Configuration.UI_MODE_TYPE_WATCH -> "watch"
            else -> "mobile"
        }
    }

    private fun launchableApps(): JSONArray {
        val queryFlags = PackageManager.MATCH_DEFAULT_ONLY
        val packageNames = linkedMapOf<String, android.content.pm.ResolveInfo>()
        val intents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        )
        for (query in intents) {
            @Suppress("DEPRECATION")
            val matches = packageManager.queryIntentActivities(query, queryFlags)
            matches.forEach { info ->
                val packageName = info.activityInfo?.packageName ?: return@forEach
                if (packageName == packageNameOfThisApp()) return@forEach
                packageNames.putIfAbsent(packageName, info)
            }
        }
        return JSONArray().apply {
            packageNames.toSortedMap(String.CASE_INSENSITIVE_ORDER).forEach { (name, info) ->
                val label = info.loadLabel(packageManager)?.toString() ?: name
                val icon = try { iconAsBase64(info.loadIcon(packageManager)) } catch (_: Exception) { "" }
                put(JSONObject().put("packageName", name).put("label", label).put("icon", icon))
            }
        }
    }

    private fun iconAsBase64(drawable: android.graphics.drawable.Drawable): String {
        val bitmap = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        val output = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 82, output)
        bitmap.recycle()
        return android.util.Base64.encodeToString(output.toByteArray(), android.util.Base64.NO_WRAP)
    }

    private fun packageNameOfThisApp() = applicationContext.packageName

    inner class GenHomeBridge {
        @JavascriptInterface fun getFormFactor(): String = formFactor()
        @JavascriptInterface fun getInstalledApps(): String = launchableApps().toString()
        @JavascriptInterface fun getMediaFolder(): String = prefs.getString("media_tree_uri", "") ?: ""
        @JavascriptInterface fun launchApp(packageName: String): Boolean {
            return try {
                val launch = packageManager.getLaunchIntentForPackage(packageName) ?: return false
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                true
            } catch (_: ActivityNotFoundException) { false }
        }
        @JavascriptInterface fun chooseMediaFolder() {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                )
                @Suppress("DEPRECATION")
                startActivityForResult(intent, folderRequest)
            }
        }
        @JavascriptInterface fun startPairing(): String {
            return try {
                val server = pairingServer ?: PairingServer(this@MainActivity).also { pairingServer = it }
                server.start().toString()
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("message", e.message ?: "Yerel sunucu başlatılamadı").toString()
            }
        }
        @JavascriptInterface fun getPairIntent(): String {
            val uri = intent?.data ?: return "{}"
            if (uri.scheme != "genhome" || uri.host != "pair") return "{}"
            return JSONObject()
                .put("host", uri.getQueryParameter("host") ?: "")
                .put("port", uri.getQueryParameter("port")?.toIntOrNull() ?: 0)
                .put("token", uri.getQueryParameter("token") ?: "")
                .toString()
        }
        @JavascriptInterface fun pairWithTarget(payload: String): String {
            return try {
                val data = JSONObject(payload)
                val result = PairingClient.connect(
                    data.optString("host"), data.optInt("port"), data.optString("token")
                )
                if (result) {
                    prefs.edit().putBoolean("is_paired", true).putString("paired_device_ip", data.optString("host")).apply()
                    JSONObject().put("ok", true).toString()
                } else JSONObject().put("ok", false).put("message", "TV eşleştirme isteğini kabul etmedi.").toString()
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("message", e.message ?: "TV ile bağlantı kurulamadı.").toString()
            }
        }
        @JavascriptInterface fun isPairingComplete(): Boolean = pairingServer?.wasPaired() ?: prefs.getBoolean("is_paired", false)
        @JavascriptInterface fun getHomeAssistantStatus(): String = homeAssistant.status().toString()
        @JavascriptInterface fun connectHomeAssistant(baseUrl: String, token: String): String = try {
            homeAssistant.connect(baseUrl, token).toString()
        } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Home Assistant bağlantısı kurulamadı.").toString() }
        @JavascriptInterface fun getHomeAssistantEntities(): String = try {
            homeAssistant.entities().toString()
        } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Cihazlar alınamadı.").toString() }
        @JavascriptInterface fun controlHomeAssistantEntity(entityId: String, turnOn: Boolean): String = try {
            homeAssistant.control(entityId, turnOn).toString()
        } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Cihaz komutu gönderilemedi.").toString() }
        @JavascriptInterface fun disconnectHomeAssistant(): String = homeAssistant.disconnect().toString()
        @JavascriptInterface fun startMediaServer(): String = try {
            val treeUri = prefs.getString("media_tree_uri", "") ?: ""
            if (treeUri.isBlank()) JSONObject().put("ok", false).put("message", "Önce paylaşılacak film klasörünü seç.").toString()
            else {
                val serviceIntent = Intent(this@MainActivity, MediaShareService::class.java).apply {
                    action = MediaShareService.ACTION_START
                    putExtra(MediaShareService.EXTRA_TREE_URI, treeUri)
                }
                startForegroundService(serviceIntent)
                JSONObject().put("ok", true).put("starting", true).toString()
            }
        } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Yerel medya sunucusu başlatılamadı.").toString() }
        @JavascriptInterface fun stopMediaServer(): String = try {
            startService(Intent(this@MainActivity, MediaShareService::class.java).setAction(MediaShareService.ACTION_STOP))
            JSONObject().put("ok", true).toString()
        } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Sunucu durdurulamadı.").toString() }
        @JavascriptInterface fun getMediaShareStatus(): String {
            val manager = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            @Suppress("DEPRECATION")
            val running = manager.getRunningServices(Int.MAX_VALUE).any { it.service.className == MediaShareService::class.java.name }
            val active = running && getSharedPreferences("gen_home_media", MODE_PRIVATE).getBoolean("active", false)
            val state = getSharedPreferences("gen_home_media", MODE_PRIVATE)
            if (!running && state.getBoolean("active", false)) state.edit().clear().apply()
            return JSONObject().put("active", active).put("host", if (active) state.getString("host", "") else "")
                .put("port", if (active) state.getInt("port", 0) else 0)
                .put("pin", if (active) state.getString("pin", "") else "").toString()
        }
        @JavascriptInterface fun discoverMediaServers(): String = try { mediaClient.discover().toString() } catch (_: Exception) { "[]" }
        @JavascriptInterface fun connectMediaServer(host: String, port: Int, pin: String): String = try {
            mediaClient.pair(host, port, pin).toString()
        } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Medya sunucusu eşleştirilemedi.").toString() }
        @JavascriptInterface fun getMediaServerStatus(): String = mediaClient.status().toString()
        @JavascriptInterface fun getMediaLibrary(): String = try { mediaClient.library().toString() } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Kütüphane alınamadı.").toString() }
        @JavascriptInterface fun disconnectMediaServer(): String = try { mediaClient.disconnect().toString() } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Sunucu bağlantısı kaldırılamadı.").toString() }
        @JavascriptInterface fun getRecentMedia(): String {
            val history = getSharedPreferences("gen_home_playback", MODE_PRIVATE).all
            val ids = history.keys.filter { it.startsWith("recentAt_") }.map { it.removePrefix("recentAt_") }
                .sortedByDescending { history["recentAt_$it"] as? Long ?: 0L }
            return JSONArray().apply { ids.take(30).forEach { id ->
                put(JSONObject().put("id", id).put("title", history["recentTitle_$id"] as? String ?: "Media")
                    .put("lastPlayed", history["recentAt_$id"] as? Long ?: 0L)
                    .put("position", history["position_$id"] as? Long ?: 0L))
            } }.toString()
        }
        @JavascriptInterface fun playSharedMedia(mediaId: String): String = try {
            val media = mediaClient.media(mediaId)
            if (!media.optBoolean("ok")) media.toString() else {
                val playIntent = Intent(this@MainActivity, MediaPlayerActivity::class.java).apply {
                    putExtra(MediaPlayerActivity.EXTRA_ID, mediaId)
                    putExtra(MediaPlayerActivity.EXTRA_URL, media.getString("url"))
                    putExtra(MediaPlayerActivity.EXTRA_TOKEN, media.getString("token"))
                    putExtra(MediaPlayerActivity.EXTRA_TITLE, media.getString("name"))
                }
                runOnUiThread { startActivity(playIntent) }
                JSONObject().put("ok", true).toString()
            }
        } catch (e: Exception) { JSONObject().put("ok", false).put("message", e.message ?: "Oynatıcı açılamadı.").toString() }
    }
}
