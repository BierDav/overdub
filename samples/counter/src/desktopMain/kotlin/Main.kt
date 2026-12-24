import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

/**
 * Without arguments it waits for `overdub dev`. With the address of a folder that `overdub publish`
 * has written, and the public key, it does what a released app does. That one has both in its code.
 */
fun main(arguments: Array<String>) {
    val isReleased = arguments.size == 2
    if (isReleased) {
        val (server, publicKey) = arguments
        Updates.start("build/files", publicKey, OverdubApp)
        thread { Updates.download(server) }
    }
    application {
        Window(onCloseRequest = ::exitApplication, title = "Counter") {
            if (!isReleased) OverdubDev(OverdubApp) { App() }
            else {
                App()
                LaunchedEffect(Unit) {
                    delay(5.seconds)
                    Updates.worked()
                }
            }
        }
    }
}
