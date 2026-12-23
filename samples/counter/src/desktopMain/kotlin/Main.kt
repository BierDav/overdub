import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import at.quickme.overdub.Overdub
import at.quickme.overdub.PatchError
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev
import java.io.File

/** Starts with the update in the file of the first argument, or watches `overdub dev`. */
fun main(arguments: Array<String>) {
    arguments.firstOrNull()?.let { install(File(it)) }
    application {
        Window(onCloseRequest = ::exitApplication, title = "Counter") {
            if (arguments.isEmpty()) OverdubDev(OverdubApp) { App() } else App()
        }
    }
}

/** A real app downloads the file, and checks who made it with `Overdub.open`. */
private fun install(update: File) {
    try {
        Overdub.install(Overdub.parse(update.readBytes(), OverdubApp))
    } catch (e: PatchError) {
        println("Starting without the update: ${e.message}")
    }
}
