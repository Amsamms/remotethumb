package io.github.amsamms.remotethumb

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The one WebSocket to the hub: receives commands, sends results. */
object Bridge {
    private const val TAG = "Bridge"
    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build()
    private val main = Handler(Looper.getMainLooper())
    private val exec = Executors.newCachedThreadPool()
    private var ws: WebSocket? = null
    private var retry = 0
    /** elapsedRealtime when the current connect attempt began / when the socket opened */
    private var attemptAt = 0L
    private var openedAt = 0L
    private var started = false
    lateinit var app: Context

    @Volatile var connected = false
    @Volatile var lastError = ""
    var stateListener: (() -> Unit)? = null

    private val reconnectR = Runnable { connect() }

    fun start(c: Context) {
        if (started) return
        started = true
        app = c.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                main.post { if (!connected) reconnectNow() }
            }
        })
        connect()
    }

    /** Something the screen or the ongoing notification shows has changed. Safe from any thread. */
    fun changed() {
        main.post {
            stateListener?.invoke()
            Notifier.refreshConn()
        }
    }

    @Synchronized
    private fun connect() {
        main.removeCallbacks(reconnectR)
        if (ws != null) return
        val base = Prefs.url.trimEnd('/')
        if (base.isBlank() || Prefs.token.isBlank()) {
            lastError = "Server URL or token missing (Setup)"
            changed()
            return
        }
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            lastError = "Server URL must start with https://"
            changed()
            return
        }
        val url = base.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/ws"
        val req = try {
            Request.Builder().url(url).header("Authorization", "Bearer " + Prefs.token).build()
        } catch (e: IllegalArgumentException) {     // a typo in the URL, or a line break in the token
            lastError = "Server URL or token is not valid"
            changed()
            return
        }
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                ConnLog.add("connected")
                retry = 0
                lastError = ""
                openedAt = SystemClock.elapsedRealtime()
                KeepAlive.online()
                val info = JSONObject()
                    .put("model", Build.MANUFACTURER + " " + Build.MODEL)
                    .put("android", Build.VERSION.RELEASE)
                    .put("app", BuildConfig.VERSION_NAME)
                webSocket.send(JSONObject().put("t", "hello").put("info", info).toString())
                changed()
            }

            override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, text)

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket, "closed $code")

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                dropped(webSocket, if (response?.code == 401) "Token rejected (Setup)" else (t.message ?: t.toString()))
        })
        // Keep the CPU awake while this attempt runs, and never leave it hanging: readTimeout is 0
        // (needed for a WebSocket), so a stalled TLS handshake or upgrade would otherwise wait
        // forever with `ws` set, and connect() would refuse to start a new attempt.
        attemptAt = SystemClock.elapsedRealtime()
        KeepAlive.pulse(40_000)
        val mine = ws
        main.postDelayed({ stuck(mine) }, 25_000)
    }

    private fun stuck(w: WebSocket?) {
        synchronized(this) { if (w == null || ws !== w || connected) return }
        ConnLog.add("connect attempt hung for 25 s: cancelled, trying again")
        w?.cancel()     // -> onFailure -> dropped -> retry
    }

    /** From the wake-up alarm: make sure a connect attempt is running (and not a stale one). */
    fun kick() {
        if (connected) return
        val inFlight = synchronized(this) { ws != null }
        if (inFlight && SystemClock.elapsedRealtime() - attemptAt < 20_000) return
        reconnectNow()
    }

    private fun dropped(w: WebSocket, why: String) {
        synchronized(this) { if (ws === w) ws = null else return }
        val was = connected
        connected = false
        lastError = why
        Log.w(TAG, "dropped: $why")
        // the log gets the real drops and the first few failed tries, not every retry of a long outage
        if (was) ConnLog.add("DROPPED after ${(SystemClock.elapsedRealtime() - openedAt) / 1000}s connected: $why")
        else if (retry < 3 || retry % 20 == 0) ConnLog.add("connect try ${retry + 1} failed: $why")
        changed()
        val delay = minOf(30L, 1L shl minOf(retry, 5)) * 1000
        retry++
        // stay awake for the retry; if the outage is long the wake-up alarm takes over (every minute)
        if (retry < 5) KeepAlive.pulse(delay + 30_000)
        if (was) KeepAlive.schedule(KeepAlive.OFFLINE_MS)
        main.postDelayed(reconnectR, delay)
    }

    fun reconnectNow() {
        synchronized(this) { ws?.cancel(); ws = null }
        if (connected) { connected = false; ConnLog.add("reconnect asked while connected: starting a fresh connection") }
        retry = 0
        connect()
    }

    private fun handle(w: WebSocket, text: String) {
        val o = try { JSONObject(text) } catch (_: Exception) { return }
        when (o.optString("t")) {
            "cmd" -> exec.execute {
                val id = o.optString("id")
                val res = try {
                    Commands.run(app, o.optString("cmd"), o.optJSONObject("args") ?: JSONObject())
                } catch (e: Throwable) {
                    JSONObject().put("ok", false).put("error", e.toString())
                }
                w.send(res.put("t", "res").put("id", id).toString())
            }
        }
    }
}
