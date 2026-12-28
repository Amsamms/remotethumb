package io.github.amsamms.remotethumb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri

object Notifier {
    const val CH_CONN = "conn"
    const val CH_CONFIRM = "confirm"
    const val CH_A11Y = "a11y_pause"
    /** `rthumb notify`: the app's own chime (res/raw/agent_note.ogg), and a silent twin. */
    const val CH_NOTE = "note"
    const val CH_NOTE_QUIET = "note_quiet"
    private const val NOTE_BASE = 2000
    private const val NOTE_SPAN = 100_000
    const val ID_CONN = 1
    const val ID_A11Y = 2
    private lateinit var app: Context
    private lateinit var nm: NotificationManager

    fun init(c: Context) {
        app = c.applicationContext
        nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannels(listOf(
            NotificationChannel(CH_CONN, "Connection", NotificationManager.IMPORTANCE_MIN),
            NotificationChannel(CH_CONFIRM, "Agent asks permission", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(CH_A11Y, "Accessibility paused", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(CH_NOTE, "Agent notifications", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A job is finished or something happened. Plays the app's own sound."
                setSound(Uri.parse("android.resource://" + app.packageName + "/" + R.raw.agent_note),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 120, 90, 120)
            },
            NotificationChannel(CH_NOTE_QUIET, "Agent notifications (silent)", NotificationManager.IMPORTANCE_LOW),
        ))
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        app, 0, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun action(code: Int, act: String, extra: (Intent) -> Unit = {}): PendingIntent {
        val i = Intent(app, ActionReceiver::class.java).setAction(act)
        extra(i)
        return PendingIntent.getBroadcast(app, code, i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    fun connNotification(): Notification {
        val state = when {
            Bridge.connected -> "Connected"
            else -> "Offline, reconnecting"
        }
        return Notification.Builder(app, CH_CONN)
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("RemoteThumb")
            .setContentText(state)
            .setContentIntent(openApp())
            .setOngoing(true)
            .build()
    }

    fun refreshConn() {
        try { nm.notify(ID_CONN, connNotification()) } catch (_: Exception) {}
    }

    fun confirm(id: String, text: String) {
        val nid = 1000 + (id.hashCode() and 0xfff)
        val n = Notification.Builder(app, CH_CONFIRM)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle("Agent asks: allow?")
            .setContentText(text.take(120))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openApp())
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            // "Yes" needs the phone to be unlocked, so nobody can approve from the lock screen
            .addAction(Notification.Action.Builder(null, "Yes",
                action(nid * 2, ActionReceiver.CONFIRM) {
                    it.putExtra("id", id).putExtra("yes", true).putExtra("nid", nid)
                }).setAuthenticationRequired(true).build())
            .addAction(Notification.Action.Builder(null, "No",
                action(nid * 2 + 1, ActionReceiver.CONFIRM) {
                    it.putExtra("id", id).putExtra("yes", false).putExtra("nid", nid)
                }).build())
            .build()
        nm.notify(nid, n)
    }

    /** Accessibility is paused: counts down to the moment it comes back by itself. */
    fun a11yPaused(at: Long) {
        val hhmm = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(at))
        val n = Notification.Builder(app, CH_A11Y)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("Accessibility paused")
            .setContentText("Back ON by itself at $hhmm")
            .setWhen(at)
            .setShowWhen(true)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .setContentIntent(openApp())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Turn on now",
                action(91, ActionReceiver.A11Y_NOW)).build())
            .addAction(Notification.Action.Builder(null, "+10 min",
                action(92, ActionReceiver.A11Y_EXTEND)).build())
            .build()
        try { nm.notify(ID_A11Y, n) } catch (_: Exception) {}
    }

    private fun noteId(id: Long) = NOTE_BASE + (id % NOTE_SPAN).toInt()

    fun cancelNote(id: Long) { try { nm.cancel(noteId(id)) } catch (_: Exception) {} }

    /** One notification from an agent; tapping it opens the Notifications list in the app. */
    fun note(n: Note, quiet: Boolean) {
        val open = PendingIntent.getActivity(app, 733,
            Intent(app, NotesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(app, if (quiet) CH_NOTE_QUIET else CH_NOTE)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(n.title.ifEmpty { noteFrom(n) })
            .setContentText(n.text.take(120))
            .setStyle(Notification.BigTextStyle().bigText(n.text.take(3000)))
            .setWhen(n.ts)
            .setShowWhen(true)
            .setContentIntent(open)
            .setAutoCancel(true)
            // swiped away in the status bar = seen: that one stops counting as unread (it stays in the list)
            .setDeleteIntent(PendingIntent.getBroadcast(app, 0,
                Intent(app, ActionReceiver::class.java).setAction(NotesWidget.SEEN)
                    .setData(Uri.parse("agentnote:" + n.id)).putExtra("id", n.id),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        if (n.title.isNotEmpty()) b.setSubText(noteFrom(n))
        try { nm.notify(noteId(n.id), b.build()) } catch (_: Exception) {}
    }

    /** Removes the agents' notifications from the status bar (they were read in the app or the widget). */
    fun clearNotes() {
        try {
            for (s in nm.activeNotifications) if (s.id in NOTE_BASE until NOTE_BASE + NOTE_SPAN) nm.cancel(s.id)
        } catch (_: Exception) {}
    }

    fun cancel(nid: Int) = nm.cancel(nid)
}
