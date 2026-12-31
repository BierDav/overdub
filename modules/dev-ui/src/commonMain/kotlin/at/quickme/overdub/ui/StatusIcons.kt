package at.quickme.overdub.ui

import androidx.compose.runtime.*

/**
 * The clock, battery and other icons that the system draws over the top of the app. Who paints
 * below them has to say how bright that is. Otherwise they keep the color for the app, which can be
 * black on the dark bar.
 */
internal fun interface StatusIcons {
    /**
     * Keeps the icons light [overDark] paint, or dark over light, whatever the app sets meanwhile.
     * Closing it gives them back to the app, with the color that the app wants by then.
     */
    fun hold(overDark: Boolean): AutoCloseable
}

/** `null` where the system draws no icons over the app. */
@Composable internal expect fun statusIcons(): StatusIcons?
