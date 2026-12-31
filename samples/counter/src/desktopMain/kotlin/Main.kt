import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import at.quickme.overdub.app.OverdubApp

/**
 * Without arguments it waits for `overdub dev`. With the address of a folder that `overdub publish`
 * has written, and the public keys, it does what a released app does. That one has both in
 * `overdub { }` of its build file and only passes the folder.
 */
fun main(arguments: Array<String>) {
    val isReleased = arguments.size >= 2
    if (isReleased) {
        OverdubApp.start("build/files", arguments.drop(1), server = arguments.first())
    }
    application {
        Window(onCloseRequest = ::exitApplication, title = "Counter") {
            if (!isReleased) Preview("desktop")
            else {
                OverdubApp.UpdateEffect()
                App()
            }
        }
    }
}
