package io.github.amsamms.remotethumb

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.service.quicksettings.TileService
import org.json.JSONObject

/**
 * Turns the app's own Accessibility service (AgentA11yService) on and off, so apps that refuse to
 * run while an accessibility service is on (some banking apps) can be used.
 *
 * Both directions work silently only after a one-time grant over adb:
 *   adb shell pm grant io.github.amsamms.remotethumb android.permission.WRITE_SECURE_SETTINGS
 * Without it: off = AgentA11yService.disableSelf(); on = open Android's Accessibility page.
 *
 * Prefs.a11yWanted remembers what the owner asked for; the watchdog in BridgeService only re-enables
 * the service while it is true.
 */
object A11yControl {
    private val main = Handler(Looper.getMainLooper())

    private fun cn(c: Context) = ComponentName(c, AgentA11yService::class.java)

    fun hasGrant(c: Context) =
        c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    private fun list(c: Context): List<String> =
        (Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "")
            .split(':').map { it.trim() }.filter { it.isNotEmpty() }

    private fun isOurs(c: Context, s: String): Boolean {
        val me = cn(c)
        return s.equals(me.flattenToString(), true) || s.equals(me.flattenToShortString(), true)
    }

    /** Listed in Android's enabled-services setting (may be listed but not yet bound). */
    fun listed(c: Context) = list(c).any { isOurs(c, it) }

    /** The service is actually running. */
    fun running() = AgentA11yService.instance != null

    fun status(c: Context): JSONObject = JSONObject()
        .put("on", running())
        .put("listed", listed(c))
        .put("wanted", Prefs.a11yWanted)
        .put("grant", hasGrant(c))
        .put("back_at", Prefs.a11yBackAt)
        .put("pause_min", Prefs.a11yPauseMin)

    private fun write(c: Context, items: List<String>) {
        val cr = c.contentResolver
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, items.joinToString(":"))
        if (items.isNotEmpty()) Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    /** Remove only our entry, keep every other service untouched. */
    private fun writeWithout(c: Context) = write(c, list(c).filterNot { isOurs(c, it) })

    private fun writeWith(c: Context) {
        val others = list(c).filterNot { isOurs(c, it) }
        write(c, others + cn(c).flattenToString())
    }

    /** Returns a short human sentence about what happened. With the grant, the pause ends by itself
     *  after Prefs.a11yPauseMin minutes (0 = no timer), so a forgotten OFF does not last for days. */
    fun off(c: Context): String {
        Prefs.a11yWanted = false
        if (hasGrant(c)) {
            writeWithout(c)
            val min = Prefs.a11yPauseMin
            if (min > 0) startTimer(c, System.currentTimeMillis() + min * 60_000L) else clearTimer(c)
            refreshTile(c)
            return if (min > 0) "Accessibility turned OFF, back ON by itself in $min min" else "Accessibility turned OFF"
        }
        clearTimer(c)
        val s = AgentA11yService.instance
        if (s != null) {
            s.disableSelf()
            refreshTile(c)
            return "Accessibility turned OFF (without the permanent grant, turning it back on needs Android Settings)"
        }
        refreshTile(c)
        return if (listed(c)) "Accessibility is listed but not running; turn it off in Android Settings"
               else "Accessibility was already OFF"
    }

    // ------------------------------------------------------------ auto turn-on timer

    /** The pause timer: Prefs.a11yBackAt is the truth; an alarm wakes the phone for it (the 30 s
     *  watchdog uses uptime, which stops while the phone sleeps), and a notification counts down. */
    private fun startTimer(c: Context, at: Long) {
        Prefs.a11yBackAt = at
        try {
            c.getSystemService(AlarmManager::class.java)
                .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(c))
        } catch (_: Exception) {}
        Notifier.a11yPaused(at)
    }

    fun clearTimer(c: Context) {
        if (Prefs.a11yBackAt == 0L) return
        Prefs.a11yBackAt = 0L
        try { c.getSystemService(AlarmManager::class.java).cancel(alarmIntent(c)) } catch (_: Exception) {}
        Notifier.cancel(Notifier.ID_A11Y)
    }

    /** After a reboot: the alarm and the notification are gone, put them back if the pause still runs. */
    fun rearm(c: Context) {
        val at = Prefs.a11yBackAt
        if (!Prefs.a11yWanted && at > System.currentTimeMillis()) startTimer(c, at)
    }

    /** "+10 min" in the notification. */
    fun extend(c: Context, min: Int = 10) {
        if (Prefs.a11yWanted || Prefs.a11yBackAt == 0L) return
        startTimer(c, maxOf(Prefs.a11yBackAt, System.currentTimeMillis()) + min * 60_000L)
    }

    private fun alarmIntent(c: Context): PendingIntent = PendingIntent.getBroadcast(c, 77,
        Intent(c, ActionReceiver::class.java).setAction(ActionReceiver.A11Y_BACK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** fromUi: an Activity may open Android Settings when the grant is missing. */
    fun on(c: Context, openSettingsIfNeeded: Boolean = true): String {
        Prefs.a11yWanted = true
        clearTimer(c)
        if (hasGrant(c)) {
            if (listed(c) && !running()) {
                // listed but not bound (crashed or stuck): remove, then add again a moment later
                writeWithout(c)
                main.postDelayed({ try { writeWith(c) } catch (_: Exception) {}; refreshTile(c) }, 400)
            } else {
                writeWith(c)
            }
            refreshTile(c)
            return "Accessibility turned ON"
        }
        if (running()) return "Accessibility is already ON"
        if (openSettingsIfNeeded) {
            try {
                c.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (_: Exception) {}
        }
        return "No permanent grant yet: turn on \"RemoteThumb agent\" in Android Settings > Accessibility"
    }

    /** Waits up to ms for the service to reach the wanted state (call off the main thread). */
    fun waitFor(on: Boolean, ms: Long = 3000) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end && running() != on) Thread.sleep(150)
    }

    private fun screenOn(c: Context) = c.getSystemService(PowerManager::class.java).isInteractive

    /** The service says it is on, but Android no longer talks to it (AgentA11yService.alive). */
    fun dead(c: Context): Boolean {
        val s = AgentA11yService.instance ?: return false
        if (!screenOn(c) || s.alive()) return false
        // right after a connect or a screen change the window list can be empty for a moment
        return !waitAlive(2500) && screenOn(c)
    }

    /** Off and on again, which gives a dead service a new connection. Needs the grant. Call off the main thread. */
    @Synchronized fun restart(c: Context): Boolean {
        if (!hasGrant(c) || !Prefs.a11yWanted) return false
        ConnLog.add("accessibility was on but not connected: restarting it")
        writeWithout(c)
        waitFor(false)
        if (!Prefs.a11yWanted) return false     // paused by hand in the meantime: leave it off
        writeWith(c)
        waitFor(true, 8000)
        return waitAlive(5000)  // connected is not enough: the first window list arrives a little later
    }

    private fun waitAlive(ms: Long): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (AgentA11yService.instance?.alive() == true) return true
            Thread.sleep(200)
        }
        return false
    }

    /** Watchdog step: re-enable only when the owner wants it on (or the pause ran out) and the grant exists. */
    fun heal(c: Context) {
        val back = Prefs.a11yBackAt
        if (!Prefs.a11yWanted && back > 0 && System.currentTimeMillis() >= back && hasGrant(c)) {
            try { on(c, openSettingsIfNeeded = false) } catch (_: Exception) {}
            return
        }
        if (!Prefs.a11yWanted || !hasGrant(c) || running()) return
        try { on(c, openSettingsIfNeeded = false) } catch (_: Exception) {}
    }

    fun refreshTile(c: Context) {
        try { TileService.requestListeningState(c, ComponentName(c, A11yTile::class.java)) } catch (_: Exception) {}
        Bridge.changed()
    }
}
