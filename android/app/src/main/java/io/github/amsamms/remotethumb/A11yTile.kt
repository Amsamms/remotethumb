package io.github.amsamms.remotethumb

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/** Quick Settings tile "RemoteThumb": one tap turns the Accessibility service off / on (some banking apps refuse to run while it is on). */
class A11yTile : TileService() {
    private val main = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        update()
    }

    override fun onClick() {
        super.onClick()
        val on = A11yControl.running() || (Prefs.a11yWanted && A11yControl.listed(this))
        if (on) {
            val msg = A11yControl.off(this)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        } else if (A11yControl.hasGrant(this)) {
            Toast.makeText(this, A11yControl.on(this, openSettingsIfNeeded = false), Toast.LENGTH_SHORT).show()
        } else {
            Prefs.a11yWanted = true
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION")
                @SuppressLint("StartActivityAndCollapseDeprecated")     // the new form needs Android 14
                startActivityAndCollapse(i)
            }
        }
        update()
        main.postDelayed({ update() }, 1200)
    }

    private fun update() {
        val t = qsTile ?: return
        val on = A11yControl.running()
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "RemoteThumb"
        t.subtitle = if (on) "On" else "Off"
        t.updateTile()
    }
}
