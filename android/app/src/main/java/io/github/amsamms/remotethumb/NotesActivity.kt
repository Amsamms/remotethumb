package io.github.amsamms.remotethumb

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** The list of notifications from agents. Opening it marks everything read; tap a line to copy or remove it. */
class NotesActivity : Activity() {
    private lateinit var list: ArrayAdapter<Note>
    /** Notes that were unread when the screen opened keep their dot while it is open. */
    private val fresh = HashSet<Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        list = object : ArrayAdapter<Note>(this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            override fun getView(i: Int, old: View?, parent: ViewGroup): View {
                val v = super.getView(i, old, parent)
                val n = getItem(i)!!
                v.findViewById<TextView>(android.R.id.text1).text = n.text
                v.findViewById<TextView>(android.R.id.text2).text = (if (n.id in fresh) "● " else "") + noteWhen(n.ts) +
                    " · " + noteFrom(n) + (if (n.kind == "voice") " · said aloud" else "") +
                    (if (n.title.isNotEmpty()) " · " + n.title else "")
                return v
            }
        }
        val empty = TextView(this).apply { text = "No notifications yet."; setPadding(pad, pad, pad, pad) }
        val view = ListView(this).apply {
            adapter = list
            setOnItemClickListener { _, _, i, _ -> list.getItem(i)?.let { menu(it) } }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(TextView(context).apply { text = "Notifications"; textSize = 24f; setPadding(pad, pad, pad, pad) })
            addView(empty)
            addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(Button(context).apply { text = "Clear all"; isAllCaps = false; setOnClickListener { NoteStore.clear() } })
        }
        view.emptyView = empty
        setContentView(box)
    }

    override fun onResume() {
        super.onResume()
        NoteStore.listener = { show() }
        show()
    }

    override fun onPause() {
        super.onPause()
        NoteStore.listener = null
    }

    private fun show() {
        val all = NoteStore.all()
        all.filter { !it.read }.forEach { fresh.add(it.id) }
        list.clear()
        list.addAll(all)
        NoteStore.markRead()    // changes nothing (and calls nobody) when all are read already
    }

    private fun menu(n: Note) {
        AlertDialog.Builder(this).setMessage(n.text)
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("notification", n.text))
            }
            .setNegativeButton("Remove") { _, _ -> NoteStore.remove(n.id) }
            .setNeutralButton("Close", null)
            .show()
    }
}
