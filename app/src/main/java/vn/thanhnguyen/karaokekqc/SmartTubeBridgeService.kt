package vn.thanhnguyen.karaokekqc

import android.content.ComponentName
import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Event-driven 2-way MediaSession bridge between Karaoke KQC LAN/WebSocket remotes
 * and SmartTube. Registers a real MediaController.Callback so play/pause/seek/track
 * changes push immediately (< 50ms) over WebSocket instead of polling every second.
 */
object SmartTubeBridge {

    private val SMARTTUBE_PACKAGES = setOf(
        "org.smarttube.stable",
        "org.smarttube.beta",
        "com.teamsmart.videomanager.tv",
        "com.liskovsoft.smarttubetv.beta",
        "com.liskovsoft.videomanager"
    )

    data class PlaybackSnapshot(
        val pkg: String,
        val posMs: Long,
        val durMs: Long,
        val isPaused: Boolean,
        val isPlaying: Boolean,
        val isBuffering: Boolean,
        val isEnded: Boolean,
        val speed: Float,
        val title: String
    )

    @Volatile private var activeController: MediaController? = null
    @Volatile private var activePkg: String = ""
    @Volatile private var listenerConnected: Boolean = false
    @Volatile var onStateChanged: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastNotifyAt = 0L
    private val notifyRunnable = Runnable {
        lastNotifyAt = SystemClock.elapsedRealtime()
        onStateChanged?.invoke()
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            dispatchStateChanged()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            dispatchStateChanged()
        }

        override fun onSessionDestroyed() {
            detachCallback()
            activeController = null
            activePkg = ""
            dispatchStateChanged()
        }
    }

    private fun dispatchStateChanged() {
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastNotifyAt
        mainHandler.removeCallbacks(notifyRunnable)
        if (elapsed >= 80L) {
            mainHandler.post(notifyRunnable)
        } else {
            mainHandler.postDelayed(notifyRunnable, 80L - elapsed)
        }
    }

    private fun detachCallback() {
        try {
            activeController?.unregisterCallback(controllerCallback)
        } catch (_: Exception) {
        }
    }

    fun isNotificationAccessEnabled(context: Context): Boolean {
        return try {
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                ?: return false
            val cn = ComponentName(context, SmartTubeBridgeService::class.java).flattenToString()
            flat.contains(cn)
        } catch (_: Exception) {
            false
        }
    }

    fun isBridgeConnected(): Boolean = listenerConnected && activeController != null

    fun connectedPackage(): String = if (isBridgeConnected()) activePkg else ""

    fun onServiceBound(connected: Boolean) {
        listenerConnected = connected
        if (!connected) {
            detachCallback()
            activeController = null
            activePkg = ""
            dispatchStateChanged()
        }
    }

    fun updateSessions(controllers: List<MediaController>?) {
        if (controllers.isNullOrEmpty()) {
            if (activeController != null) {
                detachCallback()
                activeController = null
                activePkg = ""
                dispatchStateChanged()
            }
            return
        }
        val preferred = controllers.firstOrNull { it.packageName in SMARTTUBE_PACKAGES }
        val chosen = preferred ?: controllers.firstOrNull()
        val sameToken = activeController?.sessionToken == chosen?.sessionToken
        if (!sameToken) {
            detachCallback()
            activeController = chosen
            activePkg = chosen?.packageName ?: ""
            try {
                chosen?.registerCallback(controllerCallback, mainHandler)
            } catch (_: Exception) {
            }
            dispatchStateChanged()
        }
    }

    fun refreshSessions(context: Context) {
        if (!isNotificationAccessEnabled(context)) {
            onServiceBound(false)
            return
        }
        try {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val cn = ComponentName(context, SmartTubeBridgeService::class.java)
            updateSessions(msm.getActiveSessions(cn))
        } catch (_: Exception) {
        }
    }

    fun getPlaybackSnapshot(context: Context? = null): PlaybackSnapshot? {
        if (activeController == null && context != null) {
            refreshSessions(context)
        }
        val ctrl = activeController ?: return null
        return try {
            val pb = ctrl.playbackState
            val meta = ctrl.metadata
            val stateCode = pb?.state ?: PlaybackState.STATE_NONE
            val isBuffering = stateCode == PlaybackState.STATE_BUFFERING || stateCode == PlaybackState.STATE_CONNECTING
            val isPlaying = stateCode == PlaybackState.STATE_PLAYING || stateCode == PlaybackState.STATE_FAST_FORWARDING
            val isPaused = stateCode == PlaybackState.STATE_PAUSED || stateCode == PlaybackState.STATE_STOPPED || stateCode == PlaybackState.STATE_NONE
            val durMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L
            val speed = if (pb != null && pb.playbackSpeed > 0f) pb.playbackSpeed else 1f
            var posMs = pb?.position?.coerceAtLeast(0L) ?: 0L
            if (isPlaying && !isBuffering && pb != null && pb.lastPositionUpdateTime > 0L) {
                val delta = (SystemClock.elapsedRealtime() - pb.lastPositionUpdateTime).coerceAtLeast(0L)
                posMs += (delta * speed).toLong()
            }
            if (durMs > 0L && posMs > durMs) posMs = durMs
            val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
            val nearEnd = durMs > 10000L && posMs >= (durMs - 1200L)
            val stoppedNearEnd = durMs > 5000L && posMs >= (durMs - 4000L) && (stateCode == PlaybackState.STATE_STOPPED || stateCode == PlaybackState.STATE_NONE)
            val isEnded = nearEnd || stoppedNearEnd
            PlaybackSnapshot(
                pkg = activePkg,
                posMs = posMs,
                durMs = durMs,
                isPaused = isPaused,
                isPlaying = isPlaying,
                isBuffering = isBuffering,
                isEnded = isEnded,
                speed = speed,
                title = title
            )
        } catch (_: Exception) {
            null
        }
    }

    fun play(): Boolean = exec { it.transportControls.play() }
    fun pause(): Boolean = exec { it.transportControls.pause() }
    fun seekTo(posMs: Long): Boolean = exec { it.transportControls.seekTo(posMs.coerceAtLeast(0L)) }
    fun skipToNext(): Boolean = exec { it.transportControls.skipToNext() }
    fun skipToPrevious(): Boolean = exec { it.transportControls.skipToPrevious() }

    private fun exec(block: (MediaController) -> Unit): Boolean {
        val ctrl = activeController ?: return false
        return try {
            block(ctrl)
            true
        } catch (_: Exception) {
            false
        }
    }
}

class SmartTubeBridgeService : NotificationListenerService() {

    private var sessionManager: MediaSessionManager? = null
    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        SmartTubeBridge.updateSessions(controllers)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        SmartTubeBridge.onServiceBound(true)
        try {
            val msm = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            sessionManager = msm
            val cn = ComponentName(this, SmartTubeBridgeService::class.java)
            SmartTubeBridge.updateSessions(msm.getActiveSessions(cn))
            msm.addOnActiveSessionsChangedListener(sessionsListener, cn)
        } catch (_: Exception) {
        }
    }

    override fun onListenerDisconnected() {
        try {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        SmartTubeBridge.onServiceBound(false)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        try {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Exception) {
        }
        SmartTubeBridge.onServiceBound(false)
        super.onDestroy()
    }
}
