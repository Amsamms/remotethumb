package io.github.amsamms.remotethumb

import android.app.Activity
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Foreground service: keeps the process (and the WebSocket) alive. */
class BridgeService : Service() {
    companion object {
        fun start(c: Context) {
            try {
                c.startForegroundService(Intent(c, BridgeService::class.java))
            } catch (_: Exception) {
                // background start refused; the accessibility service keeps us alive anyway
            }
        }
    }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    /** Watchdog: every 30 s, re-enable Accessibility if the owner wants it on and Android dropped it,
     *  or the pause (Prefs.a11yBackAt) has run out. */
    private val watchdog = object : Runnable {
        override fun run() {
            try { A11yControl.heal(applicationContext) } catch (_: Exception) {}
            try { KeepAlive.beat("timer") } catch (_: Exception) {}
            handler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        handler.postDelayed(watchdog, 5_000)
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(Notifier.ID_CONN, Notifier.connNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(Notifier.ID_CONN, Notifier.connNotification())
        } catch (_: Exception) {
        }
        KeepAlive.apply()
        Bridge.start(applicationContext)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class BootReceiver : BroadcastReceiver() {
    // BOOT_COMPLETED and MY_PACKAGE_REPLACED (after an update): start the service, repair Accessibility
    override fun onReceive(c: Context, i: Intent) {
        BridgeService.start(c)
        try { A11yControl.heal(c) } catch (_: Exception) {}
        try { A11yControl.rearm(c) } catch (_: Exception) {}
    }
}

/** Notification buttons, widget buttons and the wake-up alarms. */
class ActionReceiver : BroadcastReceiver() {
    companion object {
        const val CONFIRM = "io.github.amsamms.remotethumb.CONFIRM"
        /** Accessibility pause: the alarm at the end, and the notification's two buttons. */
        const val A11Y_BACK = "io.github.amsamms.remotethumb.A11Y_BACK"
        const val A11Y_NOW = "io.github.amsamms.remotethumb.A11Y_NOW"
        const val A11Y_EXTEND = "io.github.amsamms.remotethumb.A11Y_EXTEND"
    }

    override fun onReceive(c: Context, i: Intent) {
        when (i.action) {
            NotesWidget.READ -> NoteStore.markRead()
            NotesWidget.SEEN -> NoteStore.markRead(i.getLongExtra("id", 0L))
            KeepAlive.ACTION -> KeepAlive.onAlarm()
            A11Y_BACK -> A11yControl.heal(c)
            A11Y_NOW -> android.widget.Toast.makeText(c,
                A11yControl.on(c, openSettingsIfNeeded = false), android.widget.Toast.LENGTH_SHORT).show()
            A11Y_EXTEND -> A11yControl.extend(c)
            CONFIRM -> {
                val id = i.getStringExtra("id") ?: return
                val yes = i.getBooleanExtra("yes", false)
                Notifier.cancel(i.getIntExtra("nid", 0))
                answerConfirm(id, yes)
            }
        }
    }
}

fun answerConfirm(id: String, yes: Boolean) {
    val p = Commands.confirms[id] ?: return
    if (p.first.count == 0L) return   // already answered (dialog and notification both offer it)
    Notifier.cancel(1000 + (id.hashCode() and 0xfff))
    p.second[0] = yes
    p.first.countDown()
    android.os.Handler(android.os.Looper.getMainLooper()).post { MainActivity.current?.confirmDone(id) }
}

/** Remembers recent notifications (also ones already dismissed), for 2FA codes etc. */
class NotifService : NotificationListenerService() {
    companion object {
        @Volatile var instance: NotifService? = null
        private val history = ArrayDeque<JSONObject>()
        private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        private fun toJson(s: StatusBarNotification): JSONObject? {
            val e = s.notification.extras
            val title = e.getCharSequence("android.title")?.toString().orEmpty()
            val text = (e.getCharSequence("android.bigText") ?: e.getCharSequence("android.text"))?.toString().orEmpty()
            if (title.isEmpty() && text.isEmpty()) return null
            return JSONObject().put("app", s.packageName).put("title", title).put("text", text.take(1000))
                .put("time", fmt.format(Date(s.postTime))).put("key", s.key)
        }

        fun recent(n: Int): JSONArray {
            val inst = instance ?: throw IllegalStateException(
                "Notification access for RemoteThumb is OFF (Setup > Notification access)")
            val out = JSONArray()
            val seen = HashSet<String>()
            val active = try { inst.activeNotifications?.toList().orEmpty() } catch (_: Exception) { emptyList() }
            val merged = (synchronized(history) { history.toList() } +
                active.mapNotNull { toJson(it) }.map { it.put("active", true) })
                .sortedByDescending { it.optString("time") }
            for (o in merged) {
                val k = o.optString("app") + o.optString("title") + o.optString("text")
                if (!seen.add(k)) continue
                if (o.optString("app") == inst.packageName) continue
                out.put(o)
                if (out.length() >= n.coerceIn(1, 100)) break
            }
            return out
        }
    }

    override fun onListenerConnected() { instance = this }
    override fun onListenerDisconnected() { instance = null }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val o = toJson(sbn) ?: return
        synchronized(history) {
            history.addFirst(o)
            while (history.size > 80) history.removeLast()
        }
    }
}

/** Android only lets the focused app read the clipboard: come to the front for a moment. */
class ClipActivity : Activity() {
    companion object {
        @Volatile private var latch: CountDownLatch? = null
        @Volatile private var value: String = ""

        fun read(c: Context): String {
            val l = CountDownLatch(1)
            latch = l
            value = ""
            val i = Intent(c, ClipActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            (AgentA11yService.instance ?: c).startActivity(i)
            if (!l.await(12, TimeUnit.SECONDS)) throw IllegalStateException("could not read the clipboard")
            return value
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        val cm = getSystemService(ClipboardManager::class.java)
        value = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        latch?.countDown()
        finish()
        overridePendingTransition(0, 0)
    }
}
