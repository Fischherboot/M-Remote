package de.moritzsoft.remote

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * WebSocket-Client für das MoritzRemote-Backend.
 * Spricht exakt das Protokoll aus FRONTEND_SPEC.md:
 *  - direkt nach onopen: {type:"auth", key:...}
 *  - erst nach {type:"auth", ok:true} werden Steuerbefehle akzeptiert.
 * Alle Callbacks werden auf den Main-Thread gepostet.
 */
class RemoteClient {

    enum class State { DISCONNECTED, CONNECTING, CONNECTED, AUTH_FAILED }

    var onState: (State) -> Unit = {}

    private val main = Handler(Looper.getMainLooper())

    /**
     * SocketFactory mit TCP_NODELAY = true. Schaltet Nagle's Algorithm ab, damit
     * die vielen kleinen move/scroll/type-Frames sofort rausgehen statt gepuffert
     * zu werden -> flüssiger Mauszeiger & reaktionsschnelle Tastatur.
     */
    private val noDelayFactory = object : SocketFactory() {
        private val base = SocketFactory.getDefault()
        private fun tune(s: Socket): Socket {
            try { s.tcpNoDelay = true } catch (_: Exception) {}
            return s
        }
        override fun createSocket(): Socket = tune(base.createSocket())
        override fun createSocket(host: String?, port: Int): Socket =
            tune(base.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, lHost: InetAddress?, lPort: Int): Socket =
            tune(base.createSocket(host, port, lHost, lPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket =
            tune(base.createSocket(host, port))
        override fun createSocket(addr: InetAddress?, port: Int, lAddr: InetAddress?, lPort: Int): Socket =
            tune(base.createSocket(addr, port, lAddr, lPort))
    }

    private val http = OkHttpClient.Builder()
        .socketFactory(noDelayFactory)
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var ws: WebSocket? = null
    @Volatile private var authed = false
    @Volatile private var authKey: String = ""
    @Volatile private var wantOpen = false

    private fun emit(s: State) = main.post { onState(s) }

    fun connect(host: String, port: String, apiKey: String) {
        close()
        wantOpen = true
        authed = false
        authKey = apiKey
        emit(State.CONNECTING)

        val url = "ws://$host:${port.ifBlank { "8765" }}"
        val req = try {
            Request.Builder().url(url).build()
        } catch (e: Exception) {
            emit(State.DISCONNECTED); return
        }

        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // Auth-Handshake zwingend zuerst
                val o = JSONObject().put("type", "auth").put("key", authKey)
                webSocket.send(o.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = try { JSONObject(text) } catch (e: Exception) { return }
                if (m.optString("type") == "auth") {
                    if (m.optBoolean("ok", false)) {
                        authed = true
                        emit(State.CONNECTED)
                    } else {
                        authed = false
                        emit(State.AUTH_FAILED)
                    }
                }
                // pong etc. wird ignoriert (fire-and-forget)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                authed = false
                if (code == 4001) emit(State.AUTH_FAILED) else emit(State.DISCONNECTED)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                authed = false
                emit(State.DISCONNECTED)
            }
        })
    }

    fun close() {
        wantOpen = false
        authed = false
        try { ws?.close(1000, null) } catch (_: Exception) {}
        ws = null
    }

    val isReady: Boolean get() = authed

    // ---- Senden (fire-and-forget) ----
    private fun send(o: JSONObject) {
        if (!authed) return
        try { ws?.send(o.toString()) } catch (_: Exception) {}
    }

    fun move(dx: Float, dy: Float) =
        send(JSONObject().put("type", "move").put("dx", dx.toDouble()).put("dy", dy.toDouble()))

    fun scroll(dx: Int, dy: Int) =
        send(JSONObject().put("type", "scroll").put("dx", dx).put("dy", dy))

    fun click(button: String, action: String) =
        send(JSONObject().put("type", "click").put("button", button).put("action", action))

    fun arrow(direction: String, action: String) =
        send(JSONObject().put("type", "arrow").put("key", direction).put("action", action))

    fun type(text: String) =
        send(JSONObject().put("type", "type").put("text", text))

    fun key(vararg keys: String, action: String = "press") {
        val arr = JSONArray()
        keys.forEach { arr.put(it) }
        send(JSONObject().put("type", "key").put("keys", arr).put("action", action))
    }
}
