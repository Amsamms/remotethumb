package io.github.amsamms.remotethumb

import android.app.Activity
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.RemoteViews
import android.widget.RemoteViewsService
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One thing an agent told the owner: a notification (`rthumb notify`) or a line it read aloud
 * (`rthumb speak`). from = the sender's name (or "") ; kind = note | voice.
 */
data class Note(val id: Long, val ts: Long, val from: String, val title: String, val text: String,
                val kind: String, val read: Boolean)

/** The agents' notifications, kept on disk (last 200), newest last in the file. */
object NoteStore {
    private const val MAX = 200
    private val items = mutableListOf<Note>()
    private lateinit var file: File
    private val main = Handler(Looper.getMainLooper())
    /** Called on the main thread after any change (the open app redraws its list and badge). */
    var listener: (() -> Unit)? = null

    fun init(c: Context) {
        file = File(c.filesDir, "notes.json")
        try {
            val a = JSONArray(file.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                items.add(Note(o.getLong("id"), o.getLong("t"), o.optString("f"), o.optString("h"),
                    o.getString("x"), o.optString("k", "note"), o.optBoolean("r")))
            }
        } catch (_: Exception) {
        }
    }

    fun add(from: String, title: String, text: String, kind: String): Note {
        val n: Note
        synchronized(this) {
            val now = System.currentTimeMillis()
            // the id doubles as the Android notification id, so it must never repeat
            val id = maxOf(now, (items.lastOrNull()?.id ?: 0L) + 1)
            n = Note(id, now, from.trim().lowercase(), title.trim(), text, kind, false)
            items.add(n)
            while (items.size > MAX) items.removeAt(0)
            save()
        }
        changed()
        return n
    }

    /** Newest first. */
    fun all(): List<Note> = synchronized(this) { items.reversed() }

    fun unread(): Int = synchronized(this) { items.count { !it.read } }

    /** Marks everything as read; true if something changed. */
    fun markRead(): Boolean {
        synchronized(this) {
            if (items.none { !it.read }) return false
            for (i in items.indices) if (!items[i].read) items[i] = items[i].copy(read = true)
            save()
        }
        Notifier.clearNotes()
        changed()
        return true
    }

    /** One notification was swiped away in the status bar: it counts as seen. */
    fun markRead(id: Long): Boolean {
        synchronized(this) {
            val i = items.indexOfFirst { it.id == id }
            if (i < 0 || items[i].read) return false
            items[i] = items[i].copy(read = true)
            save()
        }
        Notifier.cancelNote(id)
        changed()
        return true
    }

    /** Removes one notification from the list (swiped away in the app, or its x in the widget). */
    fun remove(id: Long): Boolean {
        synchronized(this) {
            val i = items.indexOfFirst { it.id == id }
            if (i < 0) return false
            items.removeAt(i)
            save()
        }
        Notifier.cancelNote(id)
        changed()
        return true
    }

    fun clear() {
        synchronized(this) { items.clear(); save() }
        Notifier.clearNotes()
        changed()
    }

    fun json(n: Int): JSONArray {
        val a = JSONArray()
        for (x in all().take(n.coerceIn(1, MAX))) a.put(JSONObject().put("id", x.id).put("ts", x.ts)
            .put("from", x.from).put("title", x.title).put("text", x.text).put("kind", x.kind).put("read", x.read))
        return a
    }

    private fun changed() {
        main.post { listener?.invoke() }
        NotesWidget.refresh()
    }

    private fun save() {
        val a = JSONArray()
        for (x in items) a.put(JSONObject().put("id", x.id).put("t", x.ts).put("f", x.from).put("h", x.title)
            .put("x", x.text).put("k", x.kind).put("r", x.read))
        try { file.writeText(a.toString()) } catch (_: Exception) {}
    }
}

/** Display name of a note's sender. */
fun noteFrom(n: Note): String = when (n.from) {
    "" -> "Agent"
    else -> n.from.replaceFirstChar { it.uppercase() }
}

/** "14:05" for today, "24 Dec 14:05" for older ones. */
fun noteWhen(ts: Long): String {
    val day = SimpleDateFormat("yyyyMMdd", Locale.US)
    val today = day.format(Date()) == day.format(Date(ts))
    return SimpleDateFormat(if (today) "HH:mm" else "d MMM HH:mm", Locale.US).format(Date(ts))
}

/**
 * Home screen widget: the agents' notifications as a scrolling list, newest on top.
 * Header: title + how many are new, and "Mark read". Tapping the header or a line opens the
 * Notifications list in the app. Redraws are pushed by NoteStore; no timer.
 */
class NotesWidget : AppWidgetProvider() {
    companion object {
        const val READ = "io.github.amsamms.remotethumb.N_READ"
        /** A notification was swiped away in the status bar (extra "id"). */
        const val SEEN = "io.github.amsamms.remotethumb.N_SEEN"
        private const val ACCENT = 0xFF2BB8A3.toInt()
        private val main = Handler(Looper.getMainLooper())
        private val redraw = Runnable { App.ctx?.let { push(it) } }

        /** Ask for a redraw; bursts within 300 ms become one. Safe from any thread. */
        fun refresh() {
            main.removeCallbacks(redraw)
            main.postDelayed(redraw, 300)
        }

        @Suppress("DEPRECATION")
        private fun push(c: Context) {
            val mgr = AppWidgetManager.getInstance(c)
            val ids = mgr.getAppWidgetIds(ComponentName(c, NotesWidget::class.java))
            if (ids.isEmpty()) return
            try {
                mgr.updateAppWidget(ids, build(c))
                mgr.notifyAppWidgetViewDataChanged(ids, R.id.wn_list)
            } catch (_: Exception) {}
        }

        private fun openNotes(c: Context) = Intent(c, NotesActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        @Suppress("DEPRECATION")
        fun build(c: Context): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget_notes)
            val unread = NoteStore.unread()
            val title = "Agent notifications"
            val s = SpannableString(if (unread > 0) "$title  ● $unread new" else title)
            if (unread > 0) s.setSpan(ForegroundColorSpan(ACCENT), title.length, s.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            v.setTextViewText(R.id.wn_title, s)
            v.setViewVisibility(R.id.wn_read, if (unread > 0) View.VISIBLE else View.GONE)
            v.setOnClickPendingIntent(R.id.wn_read, PendingIntent.getBroadcast(c, 730,
                Intent(c, ActionReceiver::class.java).setAction(READ),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            v.setOnClickPendingIntent(R.id.wn_title, PendingIntent.getActivity(c, 731, openNotes(c),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))

            val svc = Intent(c, NotesWidgetService::class.java)
            svc.data = Uri.parse(svc.toUri(Intent.URI_INTENT_SCHEME))
            v.setRemoteAdapter(R.id.wn_list, svc)
            v.setEmptyView(R.id.wn_list, R.id.wn_empty)
            // list lines share this one intent; each line adds its own extras (open, or "n_del" = remove
            // that one), so it must be mutable. NoteTapActivity sorts out which it was.
            v.setPendingIntentTemplate(R.id.wn_list, PendingIntent.getActivity(c, 732,
                Intent(c, NoteTapActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            v.setOnClickPendingIntent(R.id.wn_empty, PendingIntent.getActivity(c, 731, openNotes(c),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            return v
        }
    }

    @Suppress("DEPRECATION")
    override fun onUpdate(c: Context, mgr: AppWidgetManager, ids: IntArray) {
        mgr.updateAppWidget(ids, build(c))
        mgr.notifyAppWidgetViewDataChanged(ids, R.id.wn_list)
    }
}

/** Feeds the lines of the notifications widget (the launcher asks for them one by one). */
class NotesWidgetService : RemoteViewsService() {
    override fun onGetViewFactory(intent: Intent): RemoteViewsFactory = Factory(applicationContext)

    private class Factory(private val c: Context) : RemoteViewsFactory {
        private var items: List<Note> = emptyList()

        override fun onCreate() {}
        override fun onDataSetChanged() { items = NoteStore.all().take(40) }
        override fun onDestroy() { items = emptyList() }
        override fun getCount() = items.size
        override fun getLoadingView(): RemoteViews? = null
        override fun getViewTypeCount() = 1
        override fun getItemId(i: Int) = items.getOrNull(i)?.id ?: i.toLong()
        override fun hasStableIds() = true

        override fun getViewAt(i: Int): RemoteViews {
            val v = RemoteViews(c.packageName, R.layout.widget_note_item)
            val n = items.getOrNull(i) ?: return v
            val head = (if (n.read) "" else "● ") + noteWhen(n.ts) + " · " + noteFrom(n) +
                (if (n.kind == "voice") " · said aloud" else "") + (if (n.title.isNotEmpty()) " · " + n.title else "")
            val s = SpannableString(head)
            if (!n.read) s.setSpan(ForegroundColorSpan(0xFF2BB8A3.toInt()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            v.setTextViewText(R.id.wn_meta, s)
            v.setTextViewText(R.id.wn_text, n.text.replace(Regex("\\s+"), " ").trim().take(300))
            v.setTextColor(R.id.wn_text, if (n.read) 0xFFB5B2AA.toInt() else 0xFFF5F3EC.toInt())
            v.setOnClickFillInIntent(R.id.wn_item, Intent())
            v.setOnClickFillInIntent(R.id.wn_del, Intent().putExtra("n_del", n.id))
            return v
        }
    }
}

/**
 * Where a tap on a line of the notifications widget lands. It shows nothing: the x of a line
 * removes that notification and the widget stays in front; a tap on the text opens the list in the app.
 * (A widget cannot see a swipe, the home screen keeps those for changing pages, hence the x.)
 */
class NoteTapActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val del = intent?.getLongExtra("n_del", 0L) ?: 0L
        if (del != 0L) NoteStore.remove(del)
        else try {
            startActivity(Intent(this, NotesActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
        finish()
    }
}
