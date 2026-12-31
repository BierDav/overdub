package at.quickme.overdub.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.ViewTreeObserver
import android.view.Window
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

@Composable
internal actual fun statusIcons(): StatusIcons? {
    val view = LocalView.current
    return remember(view) {
        view.context.window()?.let { window ->
            StatusIcons { overDark -> HeldIcons(window, isLight = !overDark) }
        }
    }
}

private tailrec fun Context.window(): Window? =
    when (this) {
        is Activity -> window
        is ContextWrapper -> baseContext.window()
        else -> null
    }

/**
 * A window has one color for its icons, and the app sets it too: at its start, for its own theme
 * and, with `enableEdgeToEdge`, after every change of the system theme. Each of these draws the
 * window again, so look before every frame.
 *
 * Android names the background, not the icons: [isLight] means dark icons. Use the class of
 * AndroidX, as nearly every app does. Before Android 15 it sets another flag than the system's own
 * controller, and once that one was used the flag of the app has no effect any more.
 */
private class HeldIcons(window: Window, private val isLight: Boolean) :
    ViewTreeObserver.OnPreDrawListener, AutoCloseable {
    // Not the view of Compose: when the app removes that one, it has left the window before this
    // is closed, and could not take the listener back.
    private val root = window.decorView
    private val bars = WindowCompat.getInsetsController(window, root)
    private var isLightForApp = bars.isAppearanceLightStatusBars

    init {
        bars.isAppearanceLightStatusBars = isLight
        root.viewTreeObserver.addOnPreDrawListener(this)
    }

    override fun onPreDraw(): Boolean {
        if (bars.isAppearanceLightStatusBars != isLight) {
            isLightForApp = !isLight
            bars.isAppearanceLightStatusBars = isLight
        }
        return true
    }

    override fun close() {
        root.viewTreeObserver.removeOnPreDrawListener(this)
        // The app can have set another color since the last frame.
        if (bars.isAppearanceLightStatusBars == isLight)
            bars.isAppearanceLightStatusBars = isLightForApp
    }
}
