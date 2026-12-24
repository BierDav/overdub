import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import app.App
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev
import kotlin.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** An app without a window that says when its picture changes, for `overdub dev`. */
fun watch(server: String) = runBlocking {
    val scene =
        ImageComposeScene(390, 844, Density(1f), coroutineContext) {
            OverdubDev(OverdubApp, server) { MaterialTheme { App() } }
        }
    var last = 0
    var time = 0L
    while (true) {
        val image = scene.render(time)
        val picture = checkNotNull(image.peekPixels()).buffer.bytes.contentHashCode()
        image.close()
        if (picture != last) println("frame ${Clock.System.now().toEpochMilliseconds()}")
        last = picture
        time += 16_000_000
        delay(8)
    }
}
