package io.github.amsamms.remotethumb

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** The app's one settings screen: connection, permissions, switches, and what the agent did last. */
class MainActivity : Activity() {
    companion object {
        /** The screen while it is in front (confirm questions are shown on it). */
        @Volatile var current: MainActivity? = null
    }

    private lateinit var status: TextView
    private lateinit var access: Switch
    private lateinit var a11y: Switch
    private lateinit var never: Switch
    private lateinit var pause: Button
    private lateinit var recent: TextView
    private lateinit var notes: Button
    private val setup = mutableListOf<Pair<Button, () -> Boolean>>()
    private val dialogs = HashMap<String, AlertDialog>()
    /** True while refresh() moves the switches, so their listeners stay quiet. */
    private var drawing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = dp(20)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        box.addView(text("RemoteThumb", 26f))
        status = text("", 16f).also { box.addView(it) }
        access = switch("Allow agent access") { Prefs.access = it }.also { box.addView(it) }
        box.addView(text("Off = the phone refuses every command.", 13f))

        box.addView(heading("Server"))
        val url = field("https://your-server/", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        url.setText(Prefs.url)
        val token = field(if (Prefs.token.isBlank()) "Token" else "Token (saved, leave empty to keep it)",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        box.addView(url)
        box.addView(token)
        box.addView(button("Save and connect") {
            Prefs.url = url.text.toString()
            if (token.text.isNotBlank()) {
                Prefs.token = token.text.toString()
                token.setText("")
                token.hint = "Token (saved, leave empty to keep it)"
            }
            Bridge.reconnectNow()
        })

        box.addView(heading("Setup"))
        box.addView(text("Give only what you want the agent to use. If Android says \"Restricted setting\", open App info, " +
            "tap the three dots, then \"Allow restricted settings\".", 13f))
        setupRow(box, "Accessibility: see and tap the screen", { A11yControl.listed(this) || !Prefs.a11yWanted }) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        setupRow(box, "Notifications: show them and ask Yes/No", { granted(Manifest.permission.POST_NOTIFICATIONS) }) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        setupRow(box, "Unrestricted battery: stay connected", {
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        }) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        setupRow(box, "Notification access: read other apps' notifications (optional)", {
            (Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
        }) { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        setupRow(box, "SMS: read messages (optional)", { granted(Manifest.permission.READ_SMS) }) {
            requestPermissions(arrayOf(Manifest.permission.READ_SMS), 2)
        }
        box.addView(button("App info") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })

        box.addView(heading("Switches"))
        never = switch("Never sleep") {
            Prefs.neverSleep = it
            KeepAlive.apply()
            ConnLog.add("Never sleep switched " + if (it) "ON" else "OFF")
        }.also { box.addView(it) }
        box.addView(text("Keeps the connection while the screen is off. Costs some battery.", 13f))
        a11y = switch("Accessibility") {
            toast(if (it) A11yControl.on(this) else A11yControl.off(this))
            a11y.postDelayed({ refresh() }, 1200)
        }.also { box.addView(it) }
        box.addView(text("Some banking, payment and other apps refuse to run while an accessibility service is on. Pause it here, then reopen that app.", 13f))
        pause = button("") {
            val all = Prefs.A11Y_PAUSES
            Prefs.a11yPauseMin = all[(all.indexOf(Prefs.a11yPauseMin) + 1) % all.size]
            refresh()
        }.also { box.addView(it) }

        box.addView(heading("Activity"))
        notes = button("") { startActivity(Intent(this, NotesActivity::class.java)) }.also { box.addView(it) }
        recent = text("", 13f).also { box.addView(it) }
        box.addView(text("Version " + BuildConfig.VERSION_NAME, 12f))

        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(box) })
        BridgeService.start(this)
    }

    override fun onResume() {
        super.onResume()
        current = this
        Bridge.stateListener = { refresh() }
        NoteStore.listener = { refresh() }
        if (!Bridge.connected) Bridge.reconnectNow()
        refresh()
        // questions asked while the app was closed: show them now
        for ((id, q) in Commands.confirmText) showConfirm(id, q)
    }

    override fun onPause() {
        super.onPause()
        if (current === this) current = null
        Bridge.stateListener = null
        NoteStore.listener = null
    }

    override fun onDestroy() {
        dialogs.values.forEach { it.dismiss() }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        // refused twice = Android no longer asks: App info is the only way left
        val refused = results.isNotEmpty() && results[0] != PackageManager.PERMISSION_GRANTED
        if (refused && !shouldShowRequestPermissionRationale(permissions[0]))
            toast("Android did not ask. Turn it on in App info > Permissions.")
        refresh()
    }

    private fun refresh() {
        drawing = true
        status.text = when {
            Bridge.connected -> "Connected"
            Bridge.lastError.isNotBlank() -> "Not connected: " + Bridge.lastError
            else -> "Connecting"
        }
        access.isChecked = Prefs.access
        never.isChecked = Prefs.neverSleep
        a11y.isChecked = A11yControl.running()
        pause.text = if (Prefs.a11yPauseMin > 0) "A pause lasts ${Prefs.a11yPauseMin} min" else "A pause lasts until I turn it on"
        for ((b, done) in setup) b.text = (if (done()) "✓  " else "○  ") + b.tag
        notes.text = "Messages from agents" + NoteStore.unread().let { if (it > 0) " ($it new)" else "" }
        recent.text = Commands.recentCommands().let {
            if (it.isEmpty()) "No commands since the app started." else "Last commands:\n" + it.joinToString("\n")
        }
        drawing = false
    }

    fun showConfirm(id: String, question: String) {
        if (isFinishing || dialogs.containsKey(id)) return
        dialogs[id] = AlertDialog.Builder(this).setTitle("Agent asks: allow?").setMessage(question).setCancelable(false)
            .setPositiveButton("Yes") { _, _ -> answerConfirm(id, true) }
            .setNegativeButton("No") { _, _ -> answerConfirm(id, false) }
            .show()
    }

    fun confirmDone(id: String) { dialogs.remove(id)?.dismiss() }

    // ------------------------------------------------------------ small view helpers

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun text(s: String, size: Float) = TextView(this).apply { text = s; textSize = size; setPadding(0, dp(4), 0, dp(4)) }
    private fun heading(s: String) = text(s, 19f).apply { setPadding(0, dp(22), 0, dp(4)); isAccessibilityHeading = true }
    private fun button(s: String, onTap: (View) -> Unit) = Button(this).apply {
        text = s; isAllCaps = false; setOnClickListener(onTap)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
    }
    private fun field(hintText: String, type: Int) = EditText(this).apply { hint = hintText; inputType = type; setSingleLine() }
        .also { it.inputType = type }       // setSingleLine drops the password dots, so set the type last
    private fun switch(s: String, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = s; textSize = 17f; minHeight = dp(48)
        setOnCheckedChangeListener { _, on -> if (!drawing) onChange(on) }
    }
    private fun setupRow(box: LinearLayout, label: String, done: () -> Boolean, onTap: () -> Unit) {
        val b = button(label) { try { onTap() } catch (_: Exception) { toast("This phone has no such settings page") } }
        b.tag = label
        b.textAlignment = View.TEXT_ALIGNMENT_VIEW_START
        setup.add(b to done)
        box.addView(b)
    }
}
