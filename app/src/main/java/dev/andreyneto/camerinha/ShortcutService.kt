package dev.andreyneto.camerinha

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/** Shared between Settings and [ShortcutService] (same process, main thread). */
object Shortcut {
    @Volatile var connected: Boolean = false
    @Volatile var learning: Boolean = false
    @Volatile var keyCode: Int = 0
        private set

    var onChanged: (() -> Unit)? = null

    fun load(context: Context) {
        keyCode = prefs(context).getInt("keyCode", 0)
    }

    fun save(context: Context, code: Int) {
        keyCode = code
        prefs(context).edit().putInt("keyCode", code).apply()
        onChanged?.invoke()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("shortcut", Context.MODE_PRIVATE)
}

/**
 * Turns a spare remote button into a one-press launcher key for Onizhal.
 * No overlay or popup service — opens the app directly.
 */
class ShortcutService : AccessibilityService() {

    override fun onServiceConnected() {
        Shortcut.load(this)
        Shortcut.connected = true
        Shortcut.onChanged?.invoke()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Shortcut.connected = false
        Shortcut.learning = false
        Shortcut.onChanged?.invoke()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (Shortcut.learning) {
            if (code in ESSENTIAL_KEYS) return false
            if (event.action == KeyEvent.ACTION_DOWN) {
                Shortcut.save(this, code)
                Shortcut.learning = false
            }
            return true
        }
        if (code == 0 || code != Shortcut.keyCode) return false
        if (event.action == KeyEvent.ACTION_UP) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return true
    }

    private companion object {
        val ESSENTIAL_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_POWER,
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
        )
    }
}
