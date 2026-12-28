package io.github.amsamms.remotethumb

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.SharedPreferences

class App : Application() {
    companion object {
        @SuppressLint("StaticFieldLeak")    // the application context lives as long as the process
        var ctx: Context? = null
    }

    override fun onCreate() {
        super.onCreate()
        ctx = this
        Prefs.init(this)
        NoteStore.init(this)
        Notifier.init(this)
        ConnLog.init(this)
        KeepAlive.init(this)
        Bridge.start(this)
        // Whatever started this process (a widget update, the notification listener, the wake-up
        // alarm): run the foreground service too, or Android soon kills the "cached" process again.
        BridgeService.start(this)
    }
}

object Prefs {
    private lateinit var sp: SharedPreferences
    fun init(c: Context) { sp = c.getSharedPreferences("cfg", Context.MODE_PRIVATE) }

    var url: String
        get() = sp.getString("url", "").orEmpty()
        set(v) = sp.edit().putString("url", v.trim()).apply()
    var token: String
        get() = sp.getString("token", "").orEmpty()
        set(v) = sp.edit().putString("token", v.trim()).apply()
    /** Master switch: false = the phone refuses every command. */
    var access: Boolean
        get() = sp.getBoolean("agent_access", true)
        set(v) = sp.edit().putBoolean("agent_access", v).apply()
    /** "Never sleep": hold a wake lock all the time so the connection survives the phone sleeping
     *  (KeepAlive). Off = only the wake-up alarm keeps it alive (gaps of a few minutes possible). */
    var neverSleep: Boolean
        get() = sp.getBoolean("never_sleep", true)
        set(v) = sp.edit().putBoolean("never_sleep", v).apply()
    /** What the owner wants for the Accessibility service (false = paused on purpose).
     *  The watchdog only re-enables it while this is true. */
    var a11yWanted: Boolean
        get() = sp.getBoolean("a11y_wanted", true)
        set(v) = sp.edit().putBoolean("a11y_wanted", v).apply()
    /** Wall-clock ms when a paused Accessibility turns itself back on (0 = no timer). */
    var a11yBackAt: Long
        get() = sp.getLong("a11y_back_at", 0L)
        set(v) = sp.edit().putLong("a11y_back_at", v).apply()
    /** Minutes a pause lasts before Accessibility comes back by itself (0 = stay off until turned on). */
    var a11yPauseMin: Int
        get() = sp.getInt("a11y_pause_min", 15).takeIf { it in A11Y_PAUSES } ?: 15
        set(v) = sp.edit().putInt("a11y_pause_min", if (v in A11Y_PAUSES) v else 15).apply()
    val A11Y_PAUSES = listOf(10, 15, 30, 0)
}
