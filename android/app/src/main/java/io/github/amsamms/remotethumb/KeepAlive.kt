package io.github.amsamms.remotethumb

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A small log kept on the phone (files/conn.log): every connect, drop, stall and wake-up, each with
 *  what the phone was doing (screen, Doze, network). Read it with the `diag` command. */
object ConnLog {
    private const val MAX = 1200
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private lateinit var app: Context
    private lateinit var file: File
    private val lines = ArrayDeque<String>()
    private var fileLines = 0

    @Synchronized fun init(c: Context) {
        app = c.applicationContext
        file = File(app.filesDir, "conn.log")
        try {
            if (file.exists()) file.readLines().filter { it.isNotBlank() }.takeLast(MAX).forEach { lines.addLast(it) }
        } catch (_: Exception) {}
        rewrite()
    }

    private fun rewrite() {
        try {
            file.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n") + "\n")
            fileLines = lines.size
        } catch (_: Exception) {}
    }

    @Synchronized fun add(event: String) {
        val line = fmt.format(Date()) + " " + event + " [" + where() + "]"
        lines.addLast(line)
        while (lines.size > MAX) lines.removeFirst()
        try {
            if (fileLines >= MAX * 2) rewrite()
            else { file.appendText(line + "\n"); fileLines++ }
        } catch (_: Exception) {}
    }

    @Synchronized fun tail(n: Int): JSONArray {
        val out = JSONArray()
        lines.toList().takeLast(n.coerceIn(1, MAX)).forEach { out.put(it) }
        return out
    }

    /** What the phone is doing right now, in a few words. */
    fun where(): String = try {
        val pm = app.getSystemService(PowerManager::class.java)
        "screen=" + (if (pm.isInteractive) "on" else "off") + " doze=" + doze(pm) +
            (if (pm.isPowerSaveMode) " saver=on" else "") + " net=" + net() +
            " lock=" + (if (KeepAlive.holding) "held" else "free")
    } catch (_: Exception) { "?" }

    fun doze(pm: PowerManager): String = when {
        pm.isDeviceIdleMode -> "deep"
        Build.VERSION.SDK_INT >= 33 && pm.isDeviceLightIdleMode -> "light"
        else -> "no"
    }

    fun net(): String {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return "none") ?: return "none"
        val base = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other"
        }
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) "$base+vpn" else base
    }
}

/** Keeps the connection alive while the phone sleeps. Three layers:
 *   1. "Never sleep" (Prefs.neverSleep, default on): a partial wake lock held all the time, so the
 *      CPU keeps running with the screen off and the reconnect timers in Bridge fire on time.
 *   2. A wake-up alarm every 4 min (every 1 min while offline) that survives sleep, Doze and a
 *      paused or killed process: it restarts the service and reconnects.
 *   3. Short wake locks around every connect attempt, so an attempt is never left half done.
 *  Android only honours 1 and 3 in Doze when the app is "Unrestricted" for battery (Setup). */
object KeepAlive {
    const val ACTION = "io.github.amsamms.remotethumb.KEEPALIVE"
    const val ONLINE_MS = 4 * 60_000L
    const val OFFLINE_MS = 60_000L
    private lateinit var app: Context
    private var hold: PowerManager.WakeLock? = null
    private var pulse: PowerManager.WakeLock? = null
    val processStart = System.currentTimeMillis()
    private var beatWall = 0L   // elapsedRealtime (counts sleep) at the last heartbeat
    private var beatUp = 0L     // uptimeMillis (stops in sleep) at the last heartbeat
    private var lastRebind = 0L
    private var offlineAlarms = 0
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun init(c: Context) {
        app = c.applicationContext
        // the newest record of the main process
        val last = try {
            val a = exits(8)
            (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("process") == app.packageName }
        } catch (_: Exception) { null }
        ConnLog.add("app process started" + (if (last != null)
            "; previous process ended " + last.optString("time") + ": " + last.optString("reason") +
                last.optString("description").let { if (it.isBlank()) "" else " ($it)" } else ""))
        apply()
        schedule(ONLINE_MS)
    }

    /** Take or drop the permanent wake lock, following the "Never sleep" switch. */
    @Synchronized fun apply() {
        try {
            if (Prefs.neverSleep) {
                val wl = hold ?: app.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "remotethumb:neversleep")
                    .also { it.setReferenceCounted(false); hold = it }
                if (!wl.isHeld) wl.acquire()
            } else hold?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
    }

    val holding: Boolean get() = hold?.isHeld == true

    /** Keep the CPU awake for a short while (a connect attempt, an alarm). Calling again extends it. */
    @Synchronized fun pulse(ms: Long) {
        try {
            val wl = pulse ?: app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "remotethumb:pulse")
                .also { it.setReferenceCounted(false); pulse = it }
            wl.acquire(ms)
        } catch (_: Exception) {}
    }

    private fun exactOk(am: AlarmManager) = am.canScheduleExactAlarms()

    /** (Re)arm the one wake-up alarm; a new call replaces the pending one. */
    fun schedule(delayMs: Long) {
        try {
            val am = app.getSystemService(AlarmManager::class.java)
            val at = SystemClock.elapsedRealtime() + delayMs
            val pi = PendingIntent.getBroadcast(app, 77,
                Intent(app, ActionReceiver::class.java).setAction(ACTION),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            if (exactOk(am)) {
                try {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                    return
                } catch (_: SecurityException) {}
            }
            am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
        } catch (_: Exception) {}
    }

    /** The socket opened: back to the slow alarm. */
    fun online() {
        offlineAlarms = 0
        schedule(ONLINE_MS)
    }

    /** The wake-up alarm fired (ActionReceiver). While offline it comes every minute for the first
     *  10 minutes, then every 4 minutes; with no network at all it only waits (Bridge reconnects by
     *  itself the moment Android reports a network). */
    fun onAlarm() {
        pulse(45_000)
        BridgeService.start(app)
        apply()
        beat("alarm")
        if (Bridge.connected) offlineAlarms = 0
        else {
            offlineAlarms++
            val first = offlineAlarms <= 3 || offlineAlarms % 10 == 0
            if (ConnLog.net() == "none") {
                if (first) ConnLog.add("alarm: offline and the phone has no network, waiting for one")
            } else {
                if (first) ConnLog.add("alarm found the app offline: reconnecting")
                Bridge.kick()
            }
        }
        schedule(if (Bridge.connected || offlineAlarms >= 10) ONLINE_MS else OFFLINE_MS)
    }

    /** Heartbeat from the 30 s watchdog and from the alarm. A long hole between two beats means
     *  nothing in the app ran: the log line says how much of it the phone's CPU was asleep
     *  (deep sleep / Doze) and how much the phone was awake but the app was paused by Android. */
    @Synchronized fun beat(src: String) {
        val wall = SystemClock.elapsedRealtime()
        val up = SystemClock.uptimeMillis()
        val limit = if (holding) 100_000L else ONLINE_MS + 90_000L
        if (beatWall != 0L && wall - beatWall > limit) {
            val gap = (wall - beatWall) / 1000
            val asleep = ((wall - beatWall) - (up - beatUp)).coerceAtLeast(0) / 1000
            ConnLog.add("STALL: nothing ran for ${gap}s (phone CPU asleep ${asleep}s, " +
                "phone awake but app paused ${(gap - asleep).coerceAtLeast(0)}s); woken by $src")
        }
        beatWall = wall
        beatUp = up
        healNotifListener(wall)
    }

    /** Android sometimes fails to bring the notification listener back after it restarts the app. */
    private fun healNotifListener(wall: Long) {
        try {
            if (NotifService.instance != null) return
            if (System.currentTimeMillis() - processStart < 60_000 || wall - lastRebind < 5 * 60_000L) return
            val on = (Settings.Secure.getString(app.contentResolver, "enabled_notification_listeners") ?: "")
                .contains(app.packageName)
            if (!on) return
            lastRebind = wall
            NotificationListenerService.requestRebind(ComponentName(app, NotifService::class.java))
            ConnLog.add("notification listener was not running: asked Android to start it again")
        } catch (_: Exception) {}
    }

    private val REASONS = mapOf(1 to "exited by itself", 2 to "killed by a signal", 3 to "low memory",
        4 to "crash", 5 to "native crash", 6 to "not responding (ANR)", 7 to "failed to start",
        8 to "permission change", 9 to "excessive resource use", 10 to "stopped on request (system or user)",
        11 to "user stopped", 12 to "dependency died", 13 to "other (killed by the system)", 14 to "freezer",
        15 to "package state change", 16 to "app updated")

    /** Why Android ended this app's last few processes (kept by Android itself, also across updates). */
    fun exits(n: Int): JSONArray {
        val out = JSONArray()
        val am = app.getSystemService(ActivityManager::class.java)
        for (e in am.getHistoricalProcessExitReasons(null, 0, n)) {
            out.put(JSONObject()
                .put("time", stamp.format(Date(e.timestamp)))
                .put("process", e.processName ?: "")
                .put("pid", e.pid)
                .put("reason", REASONS[e.reason] ?: "code ${e.reason}")
                .put("description", e.description ?: "")
                .put("importance", e.importance)
                .put("status", e.status))
        }
        return out
    }

    /** Everything needed to explain a drop, for `rthumb diag`. */
    fun diag(n: Int): JSONObject {
        val pm = app.getSystemService(PowerManager::class.java)
        val am = app.getSystemService(ActivityManager::class.java)
        val o = JSONObject()
            .put("app_version", BuildConfig.VERSION_NAME)
            .put("now", stamp.format(Date()))
            .put("process_started", stamp.format(Date(processStart)))
            .put("connected", Bridge.connected)
            .put("last_error", Bridge.lastError)
            .put("never_sleep", Prefs.neverSleep)
            .put("wake_lock_held", holding)
            .put("battery_unrestricted", pm.isIgnoringBatteryOptimizations(app.packageName))
            .put("background_restricted", am.isBackgroundRestricted)
            .put("doze", ConnLog.doze(pm))
            .put("battery_saver", pm.isPowerSaveMode)
            .put("screen_on", pm.isInteractive)
            .put("network", ConnLog.net())
            .put("notification_listener_running", NotifService.instance != null)
        try {
            o.put("exact_alarms_allowed", exactOk(app.getSystemService(AlarmManager::class.java)))
        } catch (_: Exception) {}
        try {
            // 5 exempt, 10 active, 20 working set, 30 frequent, 40 rare, 45 restricted
            o.put("standby_bucket", app.getSystemService(UsageStatsManager::class.java).appStandbyBucket)
        } catch (_: Exception) {}
        try { o.put("process_exits", exits(12)) } catch (e: Exception) { o.put("process_exits_error", e.toString()) }
        o.put("log", ConnLog.tail(n))
        return o
    }
}
