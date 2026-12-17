package com.rayneo.sonicbridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Coordinates the on-demand lifecycle of the WSS server:
 * - Wakes up automatically when media playback starts or when the user opens pairing UI.
 * - Automatically shuts down after [BridgeState.IDLE_SLEEP_MS] (60s) with no active
 *   glasses client and no playing audio, so nothing stays resident in the background.
 */
object OnDemandBridgeController {
    private const val TAG = "OnDemandBridge"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var server: WssBridgeServer? = null

    @Volatile
    private var observing = false

    @Volatile
    private var onSleepCallback: (() -> Unit)? = null

    private val idleSleepRunnable = Runnable {
        if (isIdle()) {
            Log.i(TAG, "Idle timeout reached (no audio playing & 0 clients); putting WSS bridge to sleep")
            stopServer()
            onSleepCallback?.invoke()
        }
    }

    private val snapshotObserver: (MediaSnapshot) -> Unit = {
        evaluateIdleTimer()
    }

    private val serverObserver: (ServerRuntimeInfo) -> Unit = {
        evaluateIdleTimer()
    }

    /**
     * Ensures TLS fingerprint metadata is loaded without necessarily starting the WSS socket.
     */
    fun preloadTlsInfo(context: Context) {
        if (BridgeState.serverInfo.fingerprintSha256.isNotEmpty()) return
        Thread {
            runCatching {
                val tls = TlsCertificateStore.loadOrCreate(context.applicationContext)
                BridgeState.updateServerInfo {
                    it.copy(
                        port = BridgeState.DEFAULT_PORT,
                        lanIp = tls.lanIp,
                        fingerprintSha256 = tls.sha256Fingerprint,
                    )
                }
            }
        }.start()
    }

    /**
     * Wakes the bridge on demand. Prefers starting [MediaBridgeService] so the socket stays
     * reliable while screen is off; falls back to in-process WSS if an OEM blocks background FGS.
     */
    fun wake(context: Context, reason: String) {
        if (server != null && BridgeState.serverInfo.running) {
            evaluateIdleTimer()
            return
        }
        Log.i(TAG, "Waking WSS bridge on demand (reason=$reason)")
        val startedFgs = runCatching {
            MediaBridgeService.start(context.applicationContext)
            true
        }.getOrElse { err ->
            Log.w(TAG, "ForegroundService start blocked ($reason): ${err.message}; falling back to in-process WSS")
            false
        }
        if (!startedFgs) {
            startServerInternal(context.applicationContext, onSleep = null)
        }
    }

    /**
     * Explicitly puts the bridge to sleep immediately.
     */
    fun sleep(context: Context) {
        Log.i(TAG, "Putting WSS bridge to sleep immediately")
        stopServer()
        runCatching { MediaBridgeService.stop(context.applicationContext) }
    }

    @Synchronized
    fun startServerInternal(context: Context, onSleep: (() -> Unit)?) {
        onSleepCallback = onSleep
        if (server != null && BridgeState.serverInfo.running) {
            evaluateIdleTimer()
            return
        }
        attachObservers()
        Thread {
            try {
                val tls = TlsCertificateStore.loadOrCreate(context.applicationContext)
                BridgeState.updateServerInfo {
                    it.copy(
                        port = BridgeState.DEFAULT_PORT,
                        lanIp = tls.lanIp,
                        fingerprintSha256 = tls.sha256Fingerprint,
                        lastError = null,
                    )
                }
                synchronized(this) {
                    if (server != null && BridgeState.serverInfo.running) return@Thread
                    val wss = WssBridgeServer(BridgeState.DEFAULT_PORT, tls.sslContext)
                    server = wss
                    wss.start()
                }
                evaluateIdleTimer()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start WSS server", e)
                BridgeState.updateServerInfo {
                    it.copy(running = false, idleCountdownActive = false, lastError = e.message ?: e.javaClass.simpleName)
                }
                onSleep?.invoke()
            }
        }.start()
    }

    @Synchronized
    fun stopServer() {
        mainHandler.removeCallbacks(idleSleepRunnable)
        detachObservers()
        server?.stop()
        server = null
        BridgeState.updateServerInfo {
            it.copy(running = false, clientCount = 0, idleCountdownActive = false)
        }
    }

    private fun isIdle(): Boolean {
        val info = BridgeState.serverInfo
        val snap = BridgeState.snapshot
        return info.running && info.clientCount == 0 && !snap.playing
    }

    private fun evaluateIdleTimer() {
        mainHandler.removeCallbacks(idleSleepRunnable)
        if (!BridgeState.serverInfo.running) {
            if (BridgeState.serverInfo.idleCountdownActive) {
                BridgeState.updateServerInfo { it.copy(idleCountdownActive = false) }
            }
            return
        }

        if (isIdle()) {
            if (!BridgeState.serverInfo.idleCountdownActive) {
                BridgeState.updateServerInfo { it.copy(idleCountdownActive = true) }
            }
            mainHandler.postDelayed(idleSleepRunnable, BridgeState.IDLE_SLEEP_MS)
        } else if (BridgeState.serverInfo.idleCountdownActive) {
            BridgeState.updateServerInfo { it.copy(idleCountdownActive = false) }
        }
    }

    private fun attachObservers() {
        if (observing) return
        observing = true
        BridgeState.addSnapshotListener(snapshotObserver)
        BridgeState.addServerListener(serverObserver)
    }

    private fun detachObservers() {
        if (!observing) return
        observing = false
        BridgeState.removeSnapshotListener(snapshotObserver)
        BridgeState.removeServerListener(serverObserver)
    }
}
