package dev.genhome

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView

/** Native hardware-decoded player used by phone/tablet/Android TV Gen Play clients. */
class MediaPlayerActivity : Activity() {
    private var player: ExoPlayer? = null
    private var mediaId: String = ""
    private var mediaTitle: String = ""
    private val history by lazy { getSharedPreferences("gen_home_playback", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()
        if ((resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
        mediaId = intent.getStringExtra(EXTRA_ID).orEmpty()
        val uri = intent.getStringExtra(EXTRA_URL).orEmpty()
        val token = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        mediaTitle = title
        if (uri.isBlank() || token.isBlank() || !uri.startsWith("http://")) { finish(); return }

        val requestFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(mapOf("Authorization" to "Bearer $token"))
            .setConnectTimeoutMs(6_000)
            .setReadTimeoutMs(20_000)
        val mediaSourceFactory = DefaultMediaSourceFactory(this).setDataSourceFactory(requestFactory)
        val exo = ExoPlayer.Builder(this).setMediaSourceFactory(mediaSourceFactory).build()
        player = exo
        val view = PlayerView(this).apply {
            player = exo
            useController = true
            keepScreenOn = true
            setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
            contentDescription = title
        }
        setContentView(view)
        val metadata = MediaMetadata.Builder().setTitle(title).build()
        val item = MediaItem.Builder().setUri(uri).setMediaMetadata(metadata).build()
        exo.setMediaItem(item)
        val resumeAt = history.getLong(positionKey(), 0L)
        if (resumeAt > RESUME_THRESHOLD_MS) exo.seekTo(resumeAt)
        exo.prepare()
        exo.playWhenReady = true
    }

    override fun onPause() {
        savePosition()
        super.onPause()
    }

    override fun onStop() {
        savePosition()
        super.onStop()
    }

    override fun onDestroy() {
        player?.release()
        player = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    private fun savePosition() {
        val current = player ?: return
        val duration = current.duration
        val position = current.currentPosition.coerceAtLeast(0L)
        if (duration > 0 && duration - position < END_CREDIT_CLEAR_MS) history.edit().remove(positionKey()).apply()
        else if (position > RESUME_THRESHOLD_MS) history.edit().putLong(positionKey(), position).apply()
        if (position > RESUME_THRESHOLD_MS) history.edit().putString("recentTitle_$mediaId", mediaTitle).putLong("recentAt_$mediaId", System.currentTimeMillis()).apply()
    }

    private fun positionKey() = "position_$mediaId"

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            window.insetsController?.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    companion object {
        const val EXTRA_ID = "mediaId"
        const val EXTRA_URL = "mediaUrl"
        const val EXTRA_TOKEN = "mediaToken"
        const val EXTRA_TITLE = "mediaTitle"
        private const val RESUME_THRESHOLD_MS = 15_000L
        private const val END_CREDIT_CLEAR_MS = 45_000L
    }
}
