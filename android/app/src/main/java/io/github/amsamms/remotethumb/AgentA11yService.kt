package io.github.amsamms.remotethumb

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Reads the screen and performs taps / typing / gestures for the agent. */
class AgentA11yService : AccessibilityService() {

    companion object {
        @Volatile var instance: AgentA11yService? = null
        private const val MAX_NODES = 350
    }

    /** Numbered nodes from the last dump; "tap 12" refers to these. */
    @Volatile private var nodes: List<AccessibilityNodeInfo> = emptyList()
    private val shotExec = Executors.newSingleThreadExecutor()

    override fun onServiceConnected() {
        instance = this
        Prefs.a11yWanted = true          // it is on, so the owner wants it on (Android Settings may have been used)
        A11yControl.clearTimer(this)     // a pause timer has nothing left to do
        A11yControl.refreshTile(this)
        Bridge.start(applicationContext)
        BridgeService.start(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        A11yControl.refreshTile(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------ screen dump

    /** Android keeps a copy of the screen for this service and does not always update it: after a scroll or after
     *  typing, the list could still show the old page. So every read starts by throwing that copy away. */
    private fun forgetOldScreen() {
        if (Build.VERSION.SDK_INT >= 33) clearCache()     // older versions: walk() refreshes each element instead
    }

    /** True when the last read found an app window but could not get its content. */
    @Volatile private var unread = false

    /** The content of a window. Right after a page change the first answer can be empty, so ask twice. Some pages
     *  (Wi-Fi settings on Android 14) stay unreadable: then dump() says so instead of leaving them out silently. */
    private fun rootOf(w: AccessibilityWindowInfo): AccessibilityNodeInfo? = w.root ?: run {
        Thread.sleep(200)
        w.root
    }

    private fun roots(): List<Pair<String, AccessibilityNodeInfo>> {
        forgetOldScreen()
        unread = false
        val out = mutableListOf<Pair<String, AccessibilityNodeInfo>>()
        try {
            val ws = windows.sortedByDescending { it.layer }
            for (w in ws) {
                val r = rootOf(w)
                if (r == null) {
                    if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) unread = true
                    continue
                }
                val kind = when (w.type) {
                    AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay"
                    else -> "other"
                }
                out.add(kind to r)
            }
        } catch (_: Exception) {
        }
        if (out.isEmpty()) rootInActiveWindow?.let { out.add("app" to it) }
        return out
    }

    /** False when Android dropped its side of the connection while our side still thinks it is on (seen after
     *  Android restarted the app): then no window is visible at all, not even the status bar. */
    fun alive(): Boolean = try {
        forgetOldScreen()
        windows.isNotEmpty() || rootInActiveWindow != null
    } catch (_: Exception) { false }

    /** An app's page (of [pkg], if given) is on the screen and has content. */
    fun appShown(pkg: String?): Boolean = roots().any { (kind, root) ->
        kind == "app" && root.childCount > 0 && (pkg == null || root.packageName == pkg)
    }

    fun dump(): String {
        val list = mutableListOf<AccessibilityNodeInfo>()
        val sb = StringBuilder()
        for ((kind, root) in roots()) {
            if (kind == "keyboard") {   // the keyboard's keys are noise; just say it is open
                sb.append("== keyboard is open ==\n")
                continue
            }
            sb.append("== ").append(kind).append(": ").append(root.packageName ?: "?").append(" ==\n")
            walk(root, 0, list, sb)
            if (list.size >= MAX_NODES) {
                sb.append("... (truncated, scroll or use shot)\n")
                break
            }
        }
        nodes = list
        if (unread) sb.append("(an app window is open but could not be read: run `rthumb screen` again or use `rthumb shot`)\n")
        if (list.isEmpty()) sb.append("(no readable elements: use `rthumb shot`)\n")
        return sb.toString()
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, list: MutableList<AccessibilityNodeInfo>, sb: StringBuilder) {
        if (list.size >= MAX_NODES) return
        if (Build.VERSION.SDK_INT < 33) n.refresh()
        if (!n.isVisibleToUser) return
        val text = n.text?.toString()?.trim().orEmpty()
        val desc = n.contentDescription?.toString()?.trim().orEmpty()
        val interesting = text.isNotEmpty() || desc.isNotEmpty() || n.isClickable || n.isEditable ||
            n.isScrollable || n.isCheckable || n.isLongClickable
        var childDepth = depth
        if (interesting) {
            val i = list.size
            list.add(n)
            val r = Rect().also { n.getBoundsInScreen(it) }
            val flags = buildString {
                if (n.isClickable) append('C')
                if (n.isEditable) append('E')
                if (n.isScrollable) append('S')
                if (n.isCheckable) append('K')
                if (n.isChecked) append('X')
                if (n.isFocused) append('F')
                if (!n.isEnabled) append('D')
            }
            sb.append("  ".repeat(minOf(depth, 8))).append('[').append(i).append("] ")
                .append(n.className?.toString()?.substringAfterLast('.') ?: "View")
            if (flags.isNotEmpty()) sb.append(' ').append(flags)
            if (text.isNotEmpty()) sb.append(" \"").append(text.take(140).replace("\n", " ")).append('"')
            if (n.isEditable && n.isShowingHintText) sb.append(" (hint)")
            if (desc.isNotEmpty() && desc != text) sb.append(" (").append(desc.take(100).replace("\n", " ")).append(')')
            n.viewIdResourceName?.substringAfterLast('/')?.let { sb.append(" #").append(it) }
            sb.append(" @").append(r.centerX()).append(',').append(r.centerY()).append('\n')
            childDepth = depth + 1
        }
        for (k in 0 until n.childCount) {
            val c = n.getChild(k) ?: continue
            walk(c, childDepth, list, sb)
        }
    }

    private fun node(i: Int): AccessibilityNodeInfo {
        val l = nodes
        require(i in l.indices) { "element $i is not in the last screen list (0..${l.size - 1}); run `rthumb screen`" }
        val n = l[i]
        n.refresh()
        return n
    }

    fun findText(q: String): Int {
        dump()
        val l = nodes
        val ql = q.lowercase()
        fun label(n: AccessibilityNodeInfo) =
            (n.text?.toString() ?: n.contentDescription?.toString() ?: "").trim().lowercase()
        l.indexOfFirst { label(it) == ql }.let { if (it >= 0) return it }
        l.indexOfFirst { label(it).contains(ql) }.let { if (it >= 0) return it }
        l.indexOfFirst { (it.contentDescription?.toString() ?: "").lowercase().contains(ql) }.let { if (it >= 0) return it }
        throw IllegalArgumentException("no element showing \"$q\" on screen")
    }

    // ------------------------------------------------------------ actions

    private fun inWebView(n: AccessibilityNodeInfo): Boolean {
        var p: AccessibilityNodeInfo? = n
        var up = 0
        while (p != null && up < 40) {
            if (p.className?.toString() == "android.webkit.WebView") return true
            p = p.parent; up++
        }
        return false
    }

    fun tapNode(i: Int, long: Boolean): String {
        val n = node(i)
        if (inWebView(n)) {   // web pages ignore accessibility clicks: use a real finger tap
            val r = Rect().also { n.getBoundsInScreen(it) }
            tapXY(r.centerX(), r.centerY(), long)
            return "tapped web element $i at ${r.centerX()},${r.centerY()}"
        }
        val act = if (long) AccessibilityNodeInfo.ACTION_LONG_CLICK else AccessibilityNodeInfo.ACTION_CLICK
        var p: AccessibilityNodeInfo? = n
        while (p != null) {
            if ((if (long) p.isLongClickable else p.isClickable) && p.isEnabled) {
                if (p.performAction(act)) return "clicked element $i"
                break
            }
            p = p.parent
        }
        val r = Rect().also { n.getBoundsInScreen(it) }
        tapXY(r.centerX(), r.centerY(), long)
        return "tapped element $i at ${r.centerX()},${r.centerY()}"
    }

    fun tapXY(x: Int, y: Int, long: Boolean) {
        gesture(Path().apply { moveTo(x.toFloat(), y.toFloat()) }, if (long) 800 else 60)
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Long) {
        gesture(Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }, ms)
    }

    private fun gesture(path: Path, ms: Long) {
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms.coerceIn(1, 10_000)))
            .build()
        val latch = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { latch.countDown() }
        }, null)
        if (!sent) throw IllegalStateException("gesture refused by the system")
        latch.await(ms + 3000, TimeUnit.MILLISECONDS)
        if (!ok) throw IllegalStateException("gesture was cancelled (screen off or locked?)")
    }

    fun type(i: Int?, text: String, append: Boolean): String {
        var n: AccessibilityNodeInfo? = if (i != null) node(i) else findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (n == null) throw IllegalStateException("no text field is focused; give a field number")
        if (!n.isEditable) n = editableNear(n) ?: throw IllegalStateException("element ${i ?: "focused"} is not a text field")
        if (!n.isFocused) {
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        val old = if (append && !n.isShowingHintText) n.text?.toString().orEmpty() else ""
        val b = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, old + text)
        }
        if (!n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b))
            throw IllegalStateException("the field refused the text")
        return "typed ${text.length} chars"
    }

    private fun editableNear(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        fun down(x: AccessibilityNodeInfo, d: Int): AccessibilityNodeInfo? {
            if (x.isEditable) return x
            if (d > 4) return null
            for (k in 0 until x.childCount) down(x.getChild(k) ?: continue, d + 1)?.let { return it }
            return null
        }
        down(n, 0)?.let { return it }
        var p = n.parent
        var up = 0
        while (p != null && up < 3) {
            if (p.isEditable) return p
            p = p.parent; up++
        }
        return null
    }

    fun enter(): String {
        val n = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: throw IllegalStateException("no focused text field")
        if (!n.performAction(AccessibilityAction.ACTION_IME_ENTER.id))
            throw IllegalStateException("this field has no enter action; tap the send button instead")
        return "pressed enter"
    }

    fun scroll(dir: String, i: Int?): String {
        val target = if (i != null) node(i) else {
            dump()
            nodes.filter { it.isScrollable }.maxByOrNull { Rect().also { r -> it.getBoundsInScreen(r) }.let { r -> r.width() * r.height() } }
        }
        if (target != null) {
            val a = when (dir) {
                "down" -> AccessibilityAction.ACTION_SCROLL_DOWN
                "up" -> AccessibilityAction.ACTION_SCROLL_UP
                "left" -> AccessibilityAction.ACTION_SCROLL_LEFT
                "right" -> AccessibilityAction.ACTION_SCROLL_RIGHT
                else -> throw IllegalArgumentException("dir must be up/down/left/right")
            }
            if (target.performAction(a.id)) return "scrolled $dir"
            val fallback = if (dir == "down" || dir == "right") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (target.performAction(fallback)) return "scrolled $dir"
        }
        // no scrollable element said yes: swipe across the middle of the screen
        val m = resources.displayMetrics
        val cx = m.widthPixels / 2
        val cy = m.heightPixels / 2
        val dy = m.heightPixels / 3
        val dx = m.widthPixels / 3
        when (dir) {
            "down" -> swipe(cx, cy + dy, cx, cy - dy, 350)
            "up" -> swipe(cx, cy - dy, cx, cy + dy, 350)
            "left" -> swipe(cx - dx, cy, cx + dx, cy, 300)
            "right" -> swipe(cx + dx, cy, cx - dx, cy, 300)
        }
        return "swiped $dir"
    }

    fun key(name: String): String {
        val a = when (name.lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "recent" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick", "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "lock" -> GLOBAL_ACTION_LOCK_SCREEN
            "screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            "power" -> GLOBAL_ACTION_POWER_DIALOG
            else -> throw IllegalArgumentException("unknown key $name")
        }
        if (!performGlobalAction(a)) throw IllegalStateException("key $name refused")
        return "pressed $name"
    }

    /** JPEG (max 1080 px wide) as base64. */
    fun screenshot(): String {
        val latch = CountDownLatch(1)
        var out: String? = null
        var err: String? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, shotExec, object : TakeScreenshotCallback {
            override fun onSuccess(s: ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(s.hardwareBuffer, s.colorSpace)
                        ?: throw IllegalStateException("no bitmap")
                    var bmp = hw.copy(Bitmap.Config.ARGB_8888, false)
                    s.hardwareBuffer.close()
                    if (bmp.width > 1080) {
                        bmp = Bitmap.createScaledBitmap(bmp, 1080, bmp.height * 1080 / bmp.width, true)
                    }
                    val bo = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 70, bo)
                    out = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
                } catch (e: Exception) {
                    err = e.toString()
                }
                latch.countDown()
            }

            override fun onFailure(code: Int) {
                err = "screenshot failed (code $code; 3 = too soon, try again; secure apps block it)"
                latch.countDown()
            }
        })
        latch.await(10, TimeUnit.SECONDS)
        return out ?: throw IllegalStateException(err ?: "screenshot timed out")
    }
}
