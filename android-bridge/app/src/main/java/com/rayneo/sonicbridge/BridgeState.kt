package com.rayneo.sonicbridge

import android.graphics.Bitmap
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

data class MediaSnapshot(
    val title: String = "",
    val artist: String = "",
    val playing: Boolean = false,
    val packageName: String = "",
    val lyric: String = "",
    val nextLyric: String = "",
    val coverBase64: String? = null,
    val coverBitmap: Bitmap? = null,
) {
    fun toStatusJson(): String {
        val obj = JSONObject()
        obj.put("type", "status")
        obj.put("title", title)
        obj.put("artist", artist)
        obj.put("playing", playing)
        obj.put("lyric", lyric)
        obj.put("nextLyric", nextLyric)
        if (!coverBase64.isNullOrEmpty()) {
            obj.put("coverBase64", coverBase64)
        }
        return obj.toString()
    }

    fun toLyricJson(): String {
        val obj = JSONObject()
        obj.put("type", "lyric")
        obj.put("lyric", lyric)
        obj.put("nextLyric", nextLyric)
        return obj.toString()
    }
}

data class ServerRuntimeInfo(
    val running: Boolean = false,
    val port: Int = 8765,
    val lanIp: String = "127.0.0.1",
    val fingerprintSha256: String = "",
    val clientCount: Int = 0,
    val idleCountdownActive: Boolean = false,
    val lastError: String? = null,
)

object BridgeState {
    const val DEFAULT_PORT = 8765
    const val IDLE_SLEEP_MS = 60_000L

    @Volatile
    var snapshot: MediaSnapshot = MediaSnapshot()
        private set

    @Volatile
    var serverInfo: ServerRuntimeInfo = ServerRuntimeInfo()
        private set

    @Volatile
    var actionHandler: ((String) -> Boolean)? = null

    private val snapshotListeners = CopyOnWriteArraySet<(MediaSnapshot) -> Unit>()
    private val lyricListeners = CopyOnWriteArraySet<(MediaSnapshot) -> Unit>()
    private val serverListeners = CopyOnWriteArraySet<(ServerRuntimeInfo) -> Unit>()

    fun updateSnapshot(next: MediaSnapshot) {
        snapshot = next
        for (listener in snapshotListeners) {
            runCatching { listener(next) }
        }
    }

    fun updateLyric(lyric: String, nextLyric: String = "") {
        val prev = snapshot
        if (prev.lyric == lyric && prev.nextLyric == nextLyric) return
        val updated = prev.copy(lyric = lyric, nextLyric = nextLyric)
        snapshot = updated
        for (listener in lyricListeners) {
            runCatching { listener(updated) }
        }
    }

    fun addSnapshotListener(listener: (MediaSnapshot) -> Unit) {
        snapshotListeners.add(listener)
    }

    fun removeSnapshotListener(listener: (MediaSnapshot) -> Unit) {
        snapshotListeners.remove(listener)
    }

    fun addLyricListener(listener: (MediaSnapshot) -> Unit) {
        lyricListeners.add(listener)
    }

    fun removeLyricListener(listener: (MediaSnapshot) -> Unit) {
        lyricListeners.remove(listener)
    }

    fun addServerListener(listener: (ServerRuntimeInfo) -> Unit) {
        serverListeners.add(listener)
    }

    fun removeServerListener(listener: (ServerRuntimeInfo) -> Unit) {
        serverListeners.remove(listener)
    }

    fun updateServerInfo(transform: (ServerRuntimeInfo) -> ServerRuntimeInfo) {
        val next = transform(serverInfo)
        serverInfo = next
        for (listener in serverListeners) {
            runCatching { listener(next) }
        }
    }

    fun dispatchAction(action: String): Boolean {
        return actionHandler?.invoke(action) ?: false
    }
}
