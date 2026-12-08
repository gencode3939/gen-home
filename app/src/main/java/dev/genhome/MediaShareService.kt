package dev.genhome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/** User-started foreground service: sharing is visible, local-only and stopped by explicit user action. */
class MediaShareService : Service() {
    private val prefs by lazy { getSharedPreferences("gen_home_media", MODE_PRIVATE) }
    private var server: LocalMediaHttpServer? = null
    private var nsdManager: NsdManager? = null
    private var registration: NsdManager.RegistrationListener? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSharing()
            ACTION_START -> startSharing(intent.getStringExtra(EXTRA_TREE_URI))
        }
        return START_NOT_STICKY
    }

    private fun startSharing(treeUriText: String?) {
        if (server?.isRunning() == true) return
        if (treeUriText.isNullOrBlank()) { stopSelf(); return }
        try {
            ensureChannel()
            val notification = buildNotification("Preparing the selected media folder…")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else startForeground(NOTIFICATION_ID, notification)
            val uri = Uri.parse(treeUriText)
            val instance = LocalMediaHttpServer(this, uri)
            val info = instance.start()
            server = instance
            prefs.edit().putBoolean("active", true).putString("host", info.host)
                .putInt("port", info.port).putString("pin", info.pin).apply()
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification("Local sharing active on port ${info.port}. Manage it in Gen Home."))
            registerNsd(info.port)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start local media sharing", e)
            prefs.edit().clear().apply()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun registerNsd(port: Int) {
        try {
            nsdManager = getSystemService(NsdManager::class.java)
            val info = NsdServiceInfo().apply {
                serviceName = "Gen Home Media"
                serviceType = SERVICE_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo) { }
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { Log.w(TAG, "NSD registration failed: $errorCode") }
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) { }
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { Log.w(TAG, "NSD unregistration failed: $errorCode") }
            }
            registration = listener
            nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) { Log.w(TAG, "Could not advertise local media service", e) }
    }

    private fun stopSharing() {
        try { registration?.let { nsdManager?.unregisterService(it) } } catch (_: Exception) { }
        registration = null
        nsdManager = null
        server?.stop()
        server = null
        prefs.edit().clear().apply()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "Gen Home media sharing", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows when Gen Home is sharing a user-selected media folder on the local network."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID) else Notification.Builder(this)
        return builder.setSmallIcon(R.drawable.ic_stat_genhome)
            .setContentTitle("Gen Home · local media")
            .setContentText(message)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        try { registration?.let { nsdManager?.unregisterService(it) } } catch (_: Exception) { }
        server?.stop()
        server = null
        prefs.edit().clear().apply()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "dev.genhome.action.START_MEDIA_SHARE"
        const val ACTION_STOP = "dev.genhome.action.STOP_MEDIA_SHARE"
        const val EXTRA_TREE_URI = "treeUri"
        const val SERVICE_TYPE = "_genhome-media._tcp."
        private const val TAG = "GenHomeMedia"
        private const val CHANNEL_ID = "genhome_media_share"
        private const val NOTIFICATION_ID = 3901
    }
}
