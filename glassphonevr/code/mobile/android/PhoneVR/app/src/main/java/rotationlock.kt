package viritualisres.phonevr

import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.widget.Toast

/**
 * Decides in which phone orientation the "Settings" button of InitActivity is shown.
 *
 * "both" -> always shown "horizontal" -> only shown in landscape "vertical" -> only shown in
 * portrait
 *
 * Only the Init screen settings button is affected. Headset mode has its own settings button and is
 * not touched by this.
 */
class RotationLock(private val context: Context, private val prefs: SharedPreferences) {

    companion object {
        val MODES = listOf("both", "horizontal", "vertical")
        const val KEY_MODE = "show_settings_mode"
        const val KEY_TOAST_DISABLED = "show_settings_toast_disabled"
    }

    var mode: String =
        (prefs.getString(KEY_MODE, "both") ?: "both").let { if (it in MODES) it else "both" }
        private set

    var toastDisabled: Boolean = prefs.getBoolean(KEY_TOAST_DISABLED, false)
        private set

    val modeIndex: Int
        get() = MODES.indexOf(mode)

    private var target: View? = null
    private var collapse: () -> Unit = {}
    private var lastLandscape = isLandscape()

    private fun isLandscape(): Boolean {
        val c = context.resources.configuration
        return c.screenWidthDp > c.screenHeightDp
    }

    fun settingsShown(): Boolean =
        when (mode) {
            "horizontal" -> isLandscape()
            "vertical" -> !isLandscape()
            else -> true
        }

    /** [view] is whatever holds the settings button, [onHide] closes the open settings panel. */
    fun attach(view: View, onHide: () -> Unit) {
        target = view
        collapse = onHide
        lastLandscape = isLandscape()
        refresh(announce = true)
    }

    /** the combo box in the Extra tab */
    fun setMode(index: Int) {
        mode = MODES.getOrElse(index) { "both" }
        prefs.edit().putString(KEY_MODE, mode).apply()
        refresh(announce = true)
    }

    /** the "disable orientation warning toast" checkbox in the Extra tab */
    fun setToastDisabled(disabled: Boolean) {
        toastDisabled = disabled
        prefs.edit().putBoolean(KEY_TOAST_DISABLED, disabled).apply()
    }

    /**
     * call from onConfigurationChanged, the toast only comes when the orientation really changed
     */
    fun onRotated() {
        val landscape = isLandscape()
        val changed = landscape != lastLandscape
        lastLandscape = landscape
        refresh(announce = changed)
    }

    private fun refresh(announce: Boolean) {
        val shown = settingsShown()
        target?.visibility = if (shown) View.VISIBLE else View.GONE
        if (!shown) {
            collapse()
            if (announce && !toastDisabled) {
                Toast.makeText(
                        context,
                        "Settings are hidden, rotate your phone! (Toast can be disabled in the Extra tab)",
                        Toast.LENGTH_LONG)
                    .show()
            }
        }
    }
}
