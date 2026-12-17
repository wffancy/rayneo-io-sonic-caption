package com.rayneo.sonicbridge

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Base64
import android.util.Log
import android.view.KeyEvent
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * Observes active system MediaSessions (QQ Music, NetEase Cloud Music, Spotify,
 * Apple Music, Xiaoyuzhou, etc.), syncs time-aligned lyrics (both status-bar ticker
 * lyrics and LRCLIB LRC synced by PlaybackState), and executes transport controls.
 */
class MediaNotificationListener : NotificationListenerService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lyricExecutor = Executors.newSingleThreadExecutor()

    private var sessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null

    @Volatile
    private var currentTrackKey: String = ""

    @Volatile
    private var syncedLyrics: List<LyricLine> = emptyList()

    @Volatile
    private var tickerLyricOverrideUntilMs: Long = 0L

    private val lyricTicker = object : Runnable {
        override fun run() {
            val controller = activeController ?: return
            val state = controller.playbackState ?: return
            if (!isPlayingState(state)) return

            if (SystemClock.elapsedRealtime() >= tickerLyricOverrideUntilMs && syncedLyrics.isNotEmpty()) {
                val posMs = computeLivePositionMs(state)
                val pair = LyricEngine.findActivePair(syncedLyrics, posMs)
                if (pair.current.isNotBlank()) {
                    BridgeState.updateLyric(pair.current, pair.next)
                }
            }
            mainHandler.postDelayed(this, LYRIC_TICK_MS)
        }
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            publishFromController(activeController)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            publishFromController(activeController)
        }

        override fun onSessionDestroyed() {
            refreshActiveSessions()
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            selectBestController(controllers ?: emptyList())
        }

    override fun onListenerConnected() {
        super.onListenerConnected()
        Log.i(TAG, "NotificationListener connected")
        sessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        BridgeState.actionHandler = { action -> handleMediaAction(action) }

        val component = ComponentName(this, MediaNotificationListener::class.java)
        runCatching {
            sessionManager?.addOnActiveSessionsChangedListener(sessionsChangedListener, component, mainHandler)
        }.onFailure {
            Log.w(TAG, "Failed to register sessions listener: ${it.message}")
        }
        refreshActiveSessions()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        Log.i(TAG, "NotificationListener disconnected")
        stopLyricTicker()
        detachController()
        runCatching {
            sessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        }
        BridgeState.actionHandler = null
        OnDemandBridgeController.sleep(this)
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val activePkg = activeController?.packageName ?: return
        if (sbn.packageName != activePkg) return

        val ticker = sbn.notification?.tickerText?.toString()?.trim() ?: return
        if (ticker.isBlank() || ticker.length > 120) return

        val snap = BridgeState.snapshot
        // Ignore generic track-title notifications; capture real status-bar lyric lines
        if (ticker == snap.title || ticker == "${snap.title} - ${snap.artist}" || ticker == "${snap.artist} - ${snap.title}") {
            return
        }
        tickerLyricOverrideUntilMs = SystemClock.elapsedRealtime() + 8_000L
        BridgeState.updateLyric(ticker, "")
    }

    private fun refreshActiveSessions() {
        val component = ComponentName(this, MediaNotificationListener::class.java)
        val controllers = runCatching {
            sessionManager?.getActiveSessions(component) ?: emptyList()
        }.getOrElse {
            Log.w(TAG, "getActiveSessions failed: ${it.message}")
            emptyList()
        }
        selectBestController(controllers)
    }

    private fun selectBestController(controllers: List<MediaController>) {
        val picked = controllers.firstOrNull { isPlayingState(it.playbackState) }
            ?: controllers.firstOrNull { hasTrackMetadata(it.metadata) }
            ?: controllers.firstOrNull()

        if (picked?.sessionToken != activeController?.sessionToken) {
            detachController()
            activeController = picked
            picked?.registerCallback(controllerCallback, mainHandler)
            Log.i(TAG, "Active media controller -> ${picked?.packageName ?: "none"}")
        }
        publishFromController(activeController)
    }

    private fun detachController() {
        runCatching {
            activeController?.unregisterCallback(controllerCallback)
        }
        activeController = null
    }

    private fun publishFromController(controller: MediaController?) {
        if (controller == null) {
            stopLyricTicker()
            currentTrackKey = ""
            syncedLyrics = emptyList()
            BridgeState.updateSnapshot(MediaSnapshot())
            return
        }

        val metadata = controller.metadata
        val title = firstNonBlank(
            metadata?.getString(MediaMetadata.METADATA_KEY_TITLE),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
        )
        val artist = firstNonBlank(
            metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST),
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
            metadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
            metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM),
        )
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val playbackState = controller.playbackState
        val playing = isPlayingState(playbackState)

        val newTrackKey = LyricEngine.cacheKey(title, artist)
        val trackChanged = newTrackKey != currentTrackKey
        if (trackChanged) {
            currentTrackKey = newTrackKey
            tickerLyricOverrideUntilMs = 0L
            syncedLyrics = LyricEngine.getCached(title, artist) ?: emptyList()
        }

        val rawBitmap = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

        val scaledBitmap = rawBitmap?.let { scaleSquareCover(it, 128) }
        val coverBase64 = scaledBitmap?.let { encodeJpegBase64(it) }

        val activePair = if (syncedLyrics.isNotEmpty() && playbackState != null) {
            LyricEngine.findActivePair(syncedLyrics, computeLivePositionMs(playbackState))
        } else if (!trackChanged) {
            ActiveLyricPair(BridgeState.snapshot.lyric, BridgeState.snapshot.nextLyric)
        } else {
            ActiveLyricPair("", "")
        }

        BridgeState.updateSnapshot(
            MediaSnapshot(
                title = title,
                artist = artist,
                playing = playing,
                packageName = controller.packageName ?: "",
                lyric = activePair.current,
                nextLyric = activePair.next,
                coverBase64 = coverBase64,
                coverBitmap = scaledBitmap,
            ),
        )

        if (trackChanged && title.isNotBlank() && syncedLyrics.isEmpty()) {
            loadLyricsAsync(newTrackKey, title, artist, durationMs)
        }

        if (playing) {
            OnDemandBridgeController.wake(this, reason = "playback:${controller.packageName}")
            startLyricTicker()
        } else {
            stopLyricTicker()
        }
    }

    private fun loadLyricsAsync(expectedKey: String, title: String, artist: String, durationMs: Long) {
        lyricExecutor.execute {
            val lines = LyricEngine.fetchSyncedLyrics(title, artist, durationMs)
            if (expectedKey != currentTrackKey) return@execute
            syncedLyrics = lines
            if (lines.isNotEmpty()) {
                mainHandler.post {
                    if (expectedKey != currentTrackKey) return@post
                    val state = activeController?.playbackState ?: return@post
                    val pair = LyricEngine.findActivePair(lines, computeLivePositionMs(state))
                    if (pair.current.isNotBlank()) {
                        BridgeState.updateLyric(pair.current, pair.next)
                    }
                    if (isPlayingState(state)) {
                        startLyricTicker()
                    }
                }
            }
        }
    }

    private fun startLyricTicker() {
        mainHandler.removeCallbacks(lyricTicker)
        mainHandler.postDelayed(lyricTicker, LYRIC_TICK_MS)
    }

    private fun stopLyricTicker() {
        mainHandler.removeCallbacks(lyricTicker)
    }

    private fun computeLivePositionMs(state: PlaybackState): Long {
        var pos = state.position
        if (pos < 0) pos = 0L
        if (isPlayingState(state) && state.lastPositionUpdateTime > 0) {
            val elapsed = SystemClock.elapsedRealtime() - state.lastPositionUpdateTime
            val speed = if (state.playbackSpeed > 0f) state.playbackSpeed else 1.0f
            if (elapsed > 0) {
                pos += (elapsed * speed).toLong()
            }
        }
        return pos
    }

    private fun handleMediaAction(action: String): Boolean {
        val controller = activeController ?: run {
            refreshActiveSessions()
            activeController
        }

        if (controller != null) {
            val controls = controller.transportControls
            when (action) {
                "play" -> controls.play()
                "pause" -> controls.pause()
                "toggle" -> {
                    if (isPlayingState(controller.playbackState)) controls.pause() else controls.play()
                }
                "next" -> controls.skipToNext()
                "previous" -> controls.skipToPrevious()
                else -> return false
            }
            mainHandler.postDelayed({ publishFromController(activeController) }, 350)
            return true
        }

        val keyCode = when (action) {
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            "toggle" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            else -> return false
        }
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        mainHandler.postDelayed({ refreshActiveSessions() }, 500)
        return true
    }

    private fun isPlayingState(state: PlaybackState?): Boolean {
        val s = state?.state ?: return false
        return s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING
    }

    private fun hasTrackMetadata(metadata: MediaMetadata?): Boolean {
        if (metadata == null) return false
        return !metadata.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() ||
            !metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE).isNullOrBlank()
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (v in values) {
            if (!v.isNullOrBlank()) return v.trim()
        }
        return ""
    }

    private fun scaleSquareCover(source: Bitmap, targetSize: Int): Bitmap {
        val w = source.width
        val h = source.height
        val side = minOf(w, h)
        val x = (w - side) / 2
        val y = (h - side) / 2
        val cropped = if (w == h) source else Bitmap.createBitmap(source, x, y, side, side)
        return Bitmap.createScaledBitmap(cropped, targetSize, targetSize, true)
    }

    private fun encodeJpegBase64(bitmap: Bitmap): String {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 78, out)
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    companion object {
        private const val TAG = "MediaNotificationListener"
        private const val LYRIC_TICK_MS = 250L
    }
}
