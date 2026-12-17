package com.rayneo.sonicbridge

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * Lightweight embedded RFC 6455 TLS WebSocket (WSS) server.
 * Zero external WebSocket dependencies; handles RayNeo iO `WebSocketClient` directly.
 */
class WssBridgeServer(
    private val port: Int,
    private val sslContext: SSLContext,
) {
    private val running = AtomicBoolean(false)
    private val clients = CopyOnWriteArraySet<ClientConnection>()
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var serverSocket: SSLServerSocket? = null

    private val snapshotListener: (MediaSnapshot) -> Unit = { snapshot ->
        broadcast(snapshot.toStatusJson())
    }

    private val lyricListener: (MediaSnapshot) -> Unit = { snapshot ->
        broadcast(snapshot.toLyricJson())
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return

        BridgeState.addSnapshotListener(snapshotListener)
        BridgeState.addLyricListener(lyricListener)
        executor.execute {
            try {
                val ss = sslContext.serverSocketFactory
                    .createServerSocket(port, 16, InetAddress.getByName("0.0.0.0")) as SSLServerSocket
                ss.reuseAddress = true
                serverSocket = ss

                BridgeState.updateServerInfo {
                    it.copy(running = true, port = port, lastError = null)
                }
                Log.i(TAG, "WSS server listening on 0.0.0.0:$port")

                while (running.get()) {
                    val socket = try {
                        ss.accept()
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "Accept error: ${e.message}")
                        break
                    }
                    executor.execute { handleClient(socket) }
                }
            } catch (e: Exception) {
                Log.e(TAG, "WSS server failed to start", e)
                BridgeState.updateServerInfo {
                    it.copy(running = false, lastError = e.message ?: e.javaClass.simpleName)
                }
            } finally {
                running.set(false)
                BridgeState.updateServerInfo { it.copy(running = false, clientCount = 0) }
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        BridgeState.removeSnapshotListener(snapshotListener)
        BridgeState.removeLyricListener(lyricListener)
        runCatching { serverSocket?.close() }
        serverSocket = null
        for (client in clients) {
            client.close()
        }
        clients.clear()
        BridgeState.updateServerInfo { it.copy(running = false, clientCount = 0) }
        executor.shutdownNow()
    }

    fun broadcast(text: String) {
        val frame = encodeFrame(0x1, text.toByteArray(Charsets.UTF_8))
        for (client in clients) {
            client.sendRaw(frame)
        }
    }

    private fun handleClient(socket: Socket) {
        var conn: ClientConnection? = null
        try {
            socket.soTimeout = 0
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val headers = readHttpHeaders(input) ?: return
            val wsKey = headers["sec-websocket-key"]
            if (wsKey.isNullOrBlank()) {
                // Plain HTTPS health response
                val body = BridgeState.snapshot.toStatusJson().toByteArray(Charsets.UTF_8)
                val resp = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/json; charset=utf-8\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)
                output.write(resp)
                output.write(body)
                output.flush()
                return
            }

            val accept = computeAcceptKey(wsKey.trim())
            val handshake = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: $accept\r\n\r\n")
            }.toByteArray(Charsets.US_ASCII)
            output.write(handshake)
            output.flush()

            conn = ClientConnection(socket, output)
            clients.add(conn)
            BridgeState.updateServerInfo { it.copy(clientCount = clients.size) }
            Log.i(TAG, "WSS client connected (total=${clients.size})")

            // Immediately push current media snapshot
            conn.sendRaw(encodeFrame(0x1, BridgeState.snapshot.toStatusJson().toByteArray(Charsets.UTF_8)))

            // Read WebSocket frames
            while (running.get() && !socket.isClosed) {
                val frame = readFrame(input) ?: break
                when (frame.opcode) {
                    0x8 -> {
                        conn.sendRaw(encodeFrame(0x8, ByteArray(0)))
                        break
                    }
                    0x9 -> {
                        conn.sendRaw(encodeFrame(0xA, frame.payload))
                    }
                    0x1 -> {
                        val text = frame.payload.toString(Charsets.UTF_8)
                        handleIncomingText(conn, text)
                    }
                }
            }
        } catch (e: EOFException) {
            // Normal disconnect
        } catch (e: Exception) {
            Log.w(TAG, "WSS client loop ended: ${e.message}")
        } finally {
            if (conn != null) {
                clients.remove(conn)
                conn.close()
                BridgeState.updateServerInfo { it.copy(clientCount = clients.size) }
                Log.i(TAG, "WSS client disconnected (total=${clients.size})")
            } else {
                runCatching { socket.close() }
            }
        }
    }

    private fun handleIncomingText(conn: ClientConnection, text: String) {
        runCatching {
            val json = JSONObject(text)
            when (json.optString("type")) {
                "action" -> {
                    val action = json.optString("action")
                    if (action.isNotBlank()) {
                        Log.i(TAG, "Received glasses media action: $action")
                        BridgeState.dispatchAction(action)
                        // Also echo latest snapshot promptly (and callback will push updated one)
                        conn.sendRaw(encodeFrame(0x1, BridgeState.snapshot.toStatusJson().toByteArray(Charsets.UTF_8)))
                    }
                }
                "status" -> {
                    conn.sendRaw(encodeFrame(0x1, BridgeState.snapshot.toStatusJson().toByteArray(Charsets.UTF_8)))
                }
            }
        }.onFailure {
            Log.w(TAG, "Invalid client JSON: $text", it)
        }
    }

    private fun readHttpHeaders(input: InputStream): Map<String, String>? {
        val baos = ByteArrayOutputStream()
        var matched = 0
        while (baos.size() < 16_384) {
            val b = input.read()
            if (b == -1) return null
            baos.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) break
        }
        val raw = baos.toString(Charsets.US_ASCII.name())
        val lines = raw.split("\r\n")
        if (lines.isEmpty()) return null
        val map = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase()
                val value = line.substring(colon + 1).trim()
                map[key] = value
            }
        }
        return map
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): WsFrame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null

        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()

        if (length == 126L) {
            val ext = readExact(input, 2)
            length = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (length == 127L) {
            val ext = readExact(input, 8)
            length = 0L
            for (i in 0 until 8) {
                length = (length shl 8) or (ext[i].toLong() and 0xFFL)
            }
        }

        if (length > 1_048_576L) {
            throw IllegalStateException("Frame too large: $length")
        }

        val maskKey = if (masked) readExact(input, 4) else null
        val payload = readExact(input, length.toInt())
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WsFrame(opcode, payload)
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(out, offset, count - offset)
            if (read == -1) throw EOFException()
            offset += read
        }
        return out
    }

    private fun encodeFrame(opcode: Int, payload: ByteArray): ByteArray {
        val len = payload.size
        val header = when {
            len < 126 -> byteArrayOf((0x80 or opcode).toByte(), len.toByte())
            len < 65536 -> byteArrayOf(
                (0x80 or opcode).toByte(),
                126.toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte(),
            )
            else -> byteArrayOf(
                (0x80 or opcode).toByte(),
                127.toByte(),
                0, 0, 0, 0,
                ((len ushr 24) and 0xFF).toByte(),
                ((len ushr 16) and 0xFF).toByte(),
                ((len ushr 8) and 0xFF).toByte(),
                (len and 0xFF).toByte(),
            )
        }
        return header + payload
    }

    private fun computeAcceptKey(wsKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((wsKey + WS_GUID).toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(digest, Base64.NO_WRAP)
    }

    private class ClientConnection(
        private val socket: Socket,
        private val output: OutputStream,
    ) {
        @Synchronized
        fun sendRaw(bytes: ByteArray) {
            runCatching {
                output.write(bytes)
                output.flush()
            }.onFailure {
                close()
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    companion object {
        private const val TAG = "WssBridgeServer"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}
