package io.github.amsamms.remotethumb

import android.Manifest
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.VibratorManager
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Executes one command from the bridge. Returns {"ok":true,"data":..} or {"ok":false,"error":..}. */
object Commands {
    private val main = Handler(Looper.getMainLooper())

    // confirm: request id -> (latch, answer)
    val confirms = ConcurrentHashMap<String, Pair<CountDownLatch, BooleanArray>>()
    val confirmText = ConcurrentHashMap<String, String>()

    private const val OPENED = "opened app "
    private val SCREEN_ACTIONS = setOf("tap", "type", "enter", "scroll", "swipe", "key", "open", "url", "settings", "appinfo")

    /** Last commands, newest first, for the app's screen. Names only: never the typed or read text. */
    private val recent = ArrayDeque<String>()
    fun recentCommands(): List<String> = synchronized(recent) { recent.toList() }
    private fun note(cmd: String) {
        synchronized(recent) {
            recent.addFirst(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + cmd.take(30))
            while (recent.size > 20) recent.removeLast()
        }
        Bridge.changed()
    }

    private fun ok(data: Any? = null) = JSONObject().put("ok", true).apply { if (data != null) put("data", data) }

    private fun a11y(): AgentA11yService = AgentA11yService.instance ?: throw IllegalStateException(if (!Prefs.a11yWanted)
            "Accessibility for RemoteThumb is OFF on purpose (the owner paused it" +
                (if (Prefs.a11yBackAt > 0) "; it comes back by itself at " +
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(Prefs.a11yBackAt)) else "") +
                "). Turn it on with `rthumb a11y on` only if the owner asked."
            else "Accessibility for RemoteThumb is OFF (Settings > Accessibility > RemoteThumb agent, or `rthumb a11y on`)")

    /** Before a command that needs the screen: repair a connection that Android dropped. */
    private fun checkA11y(c: Context) {
        if (AgentA11yService.instance == null || !A11yControl.dead(c)) return
        if (!A11yControl.restart(c)) throw IllegalStateException("Accessibility for RemoteThumb is on, but Android " +
            "disconnected it. The owner must turn it off and on again in Settings > Accessibility > RemoteThumb agent")
    }

    private fun onMain(block: () -> Unit) {
        val l = CountDownLatch(1)
        main.post { try { block() } finally { l.countDown() } }
        l.await(5, TimeUnit.SECONDS)
    }

    fun run(c: Context, cmd: String, a: JSONObject): JSONObject {
        if (!Prefs.access) return JSONObject().put("ok", false).put("error",
            "Agent access is OFF: the owner turned it off in the RemoteThumb app. Do not retry; ask the owner to turn it back on.")
        note(cmd)
        // While a Yes/No question is waiting, only the owner's finger touches the screen: otherwise an
        // agent could tap Yes on its own question.
        if (cmd in SCREEN_ACTIONS && confirms.isNotEmpty()) return JSONObject().put("ok", false).put("error",
            "a Yes/No question is waiting for the owner's answer; screen actions are blocked until then")
        if (cmd == "screen" || cmd == "screenshot" || cmd in SCREEN_ACTIONS) checkA11y(c)
        return when (cmd) {
            "screen" -> ok(JSONObject().put("text", a11y().dump()))
            "tap" -> act(a) {
                val s = a11y()
                when {
                    a.has("i") -> s.tapNode(a.getInt("i"), a.optBoolean("long"))
                    a.has("x") -> { s.tapXY(a.getInt("x"), a.getInt("y"), a.optBoolean("long")); "tapped ${a.getInt("x")},${a.getInt("y")}" }
                    a.has("text") -> s.tapNode(s.findText(a.getString("text")), a.optBoolean("long"))
                    else -> throw IllegalArgumentException("tap needs i, x/y or text")
                }
            }
            "type" -> act(a) {
                a11y().type(if (a.has("i")) a.getInt("i") else null, a.getString("text"), a.optBoolean("append"))
            }
            "enter" -> act(a) { a11y().enter() }
            "scroll" -> act(a) { a11y().scroll(a.optString("dir", "down"), if (a.has("i")) a.getInt("i") else null) }
            "swipe" -> act(a) {
                a11y().swipe(a.getInt("x1"), a.getInt("y1"), a.getInt("x2"), a.getInt("y2"), a.optLong("ms", 350))
                "swiped"
            }
            "key" -> act(a) { a11y().key(a.getString("name")) }
            "open" -> act(a, opens = true) { open(c, a.getString("target")) }
            "url" -> act(a, opens = true) {
                launch(c, Intent(Intent.ACTION_VIEW, Uri.parse(a.getString("url"))))
                "opened link"
            }
            "settings" -> act(a, opens = true) {
                // clear task: if this page was opened before, Android would only bring back whatever Settings shows now
                launch(c, Intent(a.optString("action", Settings.ACTION_SETTINGS)).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK))
                "opened settings"
            }
            "appinfo" -> act(a, opens = true) {
                launch(c, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + a.getString("pkg"))))
                "opened app info"
            }
            "apps" -> ok(JSONObject().put("text", apps(c, a.optString("filter"))))
            "screenshot" -> ok(JSONObject().put("jpeg_b64", a11y().screenshot()))
            "sms" -> ok(sms(c, a.optInt("n", 5), a.optString("from")))
            "notifs" -> ok(NotifService.recent(a.optInt("n", 10)))
            "clip_get" -> ok(JSONObject().put("text", ClipActivity.read(c)))
            "clip_set" -> {
                onMain {
                    c.getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("agent", a.getString("text")))
                }
                ok()
            }
            "speak" -> {
                if (a.optBoolean("buzz", true)) try {
                    c.getSystemService(VibratorManager::class.java).defaultVibrator
                        .vibrate(VibrationEffect.createWaveform(longArrayOf(0, 300, 150, 300), -1))
                    Thread.sleep(800)
                } catch (_: Exception) {}
                // what was said also lands in the Notifications list, in case nobody heard it
                if (a.optBoolean("log", true) && a.getString("text").isNotBlank())
                    NoteStore.add(a.optString("from"), "", a.getString("text").trim().take(4000), "voice")
                ok(JSONObject().put("text", Speaker.say(c, a.getString("text"), a.optString("stream", "alarm"),
                    a.optInt("times", 1), a.optString("lang"))))
            }
            "notify" -> {
                val text = a.getString("text").trim().take(4000)
                if (text.isEmpty()) throw IllegalArgumentException("notify needs text")
                val quiet = !a.optBoolean("sound", true)
                val n = NoteStore.add(a.optString("from"), a.optString("title").take(80), text, "note")
                Notifier.note(n, quiet)
                var msg = "notification shown" + (if (quiet) " (silent)" else " with sound") +
                    ", ${NoteStore.unread()} unread in the list"
                if (a.optBoolean("speak")) msg += try {
                    "; " + Speaker.say(c, text, a.optString("stream", "alarm"), 1, a.optString("lang"))
                } catch (e: Exception) { "; reading it aloud failed: ${e.message}" }
                ok(JSONObject().put("text", msg))
            }
            "notes" -> when (val action = a.optString("action", "list")) {
                "list" -> ok(JSONObject().put("unread", NoteStore.unread()).put("list", NoteStore.json(a.optInt("n", 10))))
                "read" -> { NoteStore.markRead(); ok(JSONObject().put("text", "all marked as read")) }
                "clear" -> { NoteStore.clear(); ok(JSONObject().put("text", "notification list cleared")) }
                else -> throw IllegalArgumentException("notes action must be list, read or clear, not $action")
            }
            "toast" -> { onMain { Toast.makeText(c, a.getString("text"), Toast.LENGTH_LONG).show() }; ok() }
            "vibrate" -> {
                c.getSystemService(VibratorManager::class.java).defaultVibrator
                    .vibrate(VibrationEffect.createOneShot(a.optLong("ms", 400).coerceIn(10, 5000), VibrationEffect.DEFAULT_AMPLITUDE))
                ok()
            }
            "info" -> ok(info(c))
            "diag" -> ok(KeepAlive.diag(a.optInt("n", 80)))
            "a11y" -> when (val action = a.optString("action", "status")) {
                "status" -> ok(A11yControl.status(c))
                "on", "off" -> {
                    val msg = if (action == "on") A11yControl.on(c, openSettingsIfNeeded = true) else A11yControl.off(c)
                    A11yControl.waitFor(action == "on", if (action == "on") 8000 else 3000)
                    ok(A11yControl.status(c).put("text", msg))
                }
                else -> throw IllegalArgumentException("a11y action must be status, on or off")
            }
            "wake" -> {
                @Suppress("DEPRECATION")
                val wl = c.getSystemService(PowerManager::class.java).newWakeLock(
                    PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                    "remotethumb:wake")
                wl.acquire(3000)
                Thread.sleep(800)
                ok(info(c))
            }
            "confirm" -> confirm(a.getString("text"), a.optLong("timeout", 140))
            else -> JSONObject().put("ok", false).put("error", "unknown command $cmd")
        }
    }

    /** Runs an action, then (unless screen=false) waits and returns the new screen. */
    private fun act(a: JSONObject, opens: Boolean = false, block: () -> String): JSONObject {
        val msg = block()
        val d = JSONObject().put("text", msg)
        if (a.optBoolean("screen", true) && AgentA11yService.instance != null) {
            Thread.sleep(a.optLong("wait", 900).coerceIn(0, 15000))
            // a page that was just opened can take a while to draw: without this the list would be empty
            val end = System.currentTimeMillis() + 12_000
            val pkg = msg.takeIf { it.startsWith(OPENED) }?.removePrefix(OPENED)
            while (opens && !a11y().appShown(pkg) && System.currentTimeMillis() < end) Thread.sleep(300)
            if (opens && !a11y().appShown(pkg)) d.put("text", "$msg (its page has not appeared yet: run `rthumb screen` again)")
            d.put("screen", a11y().dump())
        }
        return ok(d)
    }

    private fun launch(c: Context, i: Intent) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // starting from the accessibility service is allowed from the background
        val ctx: Context = AgentA11yService.instance ?: c
        ctx.startActivity(i)
    }

    private fun launcherApps(c: Context): List<Pair<String, String>> {
        val pm = c.packageManager
        val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(q, 0)
            .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    private fun apps(c: Context, filter: String): String {
        val f = filter.lowercase()
        return launcherApps(c).filter { f.isEmpty() || it.first.lowercase().contains(f) || it.second.contains(f) }
            .joinToString("\n") { "${it.first} | ${it.second}" }
    }

    private fun open(c: Context, target: String): String {
        val pm = c.packageManager
        var pkg = target.trim()
        if (pm.getLaunchIntentForPackage(pkg) == null) {
            val t = pkg.lowercase()
            val all = launcherApps(c)
            val hit = all.firstOrNull { it.first.lowercase() == t }
                ?: all.firstOrNull { it.first.lowercase().startsWith(t) }
                ?: all.firstOrNull { it.first.lowercase().contains(t) }
                ?: all.firstOrNull { it.second.lowercase().contains(t) }
                ?: throw IllegalArgumentException("no app matching \"$target\" (try `rthumb apps`)")
            pkg = hit.second
        }
        launch(c, pm.getLaunchIntentForPackage(pkg)!!)
        return OPENED + pkg
    }

    private fun sms(c: Context, n: Int, from: String): JSONArray {
        if (c.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED)
            throw IllegalStateException("SMS permission is not granted (open RemoteThumb > Setup)")
        val out = JSONArray()
        val sel = if (from.isNotBlank()) "address LIKE ?" else null
        val args = if (from.isNotBlank()) arrayOf("%$from%") else null
        c.contentResolver.query(Uri.parse("content://sms/inbox"), arrayOf("address", "body", "date", "read"),
            sel, args, "date DESC")?.use { cur ->
            while (cur.moveToNext() && out.length() < n.coerceIn(1, 100)) {
                out.put(JSONObject()
                    .put("from", cur.getString(0))
                    .put("body", cur.getString(1))
                    .put("time", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(java.util.Date(cur.getLong(2))))
                    .put("read", cur.getInt(3) == 1))
            }
        }
        return out
    }

    fun info(c: Context): JSONObject {
        val bm = c.getSystemService(BatteryManager::class.java)
        val wm = c.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        val nl = Settings.Secure.getString(c.contentResolver, "enabled_notification_listeners") ?: ""
        return JSONObject()
            .put("model", Build.MANUFACTURER + " " + Build.MODEL)
            .put("android", Build.VERSION.RELEASE)
            .put("font_scale", c.resources.configuration.fontScale.toDouble())
            .put("screen_px", "${wm.width()}x${wm.height()}")
            .put("screen_on", c.getSystemService(PowerManager::class.java).isInteractive)
            .put("locked", c.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            .put("battery_pct", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            .put("charging", bm.isCharging)
            .put("accessibility", AgentA11yService.instance != null)
            .put("accessibility_wanted", Prefs.a11yWanted)
            .put("secure_settings_grant", A11yControl.hasGrant(c))
            .put("notification_access", nl.contains(c.packageName))
            .put("notification_listener_running", NotifService.instance != null)
            .put("battery_unrestricted", c.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(c.packageName))
            .put("never_sleep", Prefs.neverSleep)
            .put("sms_permission", c.checkSelfPermission(Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED)
            .put("app_version", BuildConfig.VERSION_NAME)
    }

    private fun confirm(text: String, timeoutS: Long): JSONObject {
        val id = java.util.UUID.randomUUID().toString().take(8)
        val latch = CountDownLatch(1)
        val ans = BooleanArray(1)
        confirms[id] = latch to ans
        confirmText[id] = text
        Notifier.confirm(id, text)
        main.post { MainActivity.current?.showConfirm(id, text) }
        try { Commands.run(Bridge.app, "vibrate", JSONObject().put("ms", 300)) } catch (_: Exception) {}
        val answered = latch.await(timeoutS.coerceIn(10, 600), TimeUnit.SECONDS)
        confirms.remove(id)
        confirmText.remove(id)
        Notifier.cancel(1000 + (id.hashCode() and 0xfff))
        if (!answered) main.post { MainActivity.current?.confirmDone(id) }
        return ok(JSONObject().put("answer", answered && ans[0]).put("answered", answered))
    }
}
