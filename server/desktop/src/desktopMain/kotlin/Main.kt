import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.singleWindowApplication
import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.console.Action
import at.quickme.overdub.console.Console
import at.quickme.overdub.console.Look
import at.quickme.overdub.console.Mark
import at.quickme.overdub.console.Platform
import at.quickme.overdub.console.Soft
import at.quickme.overdub.console.Title
import io.ktor.client.HttpClient
import io.ktor.client.engine.java.Java
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.util.prefs.Preferences
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The key and the app on the server that this console gets its own updates from. Whoever builds the
 * console sets both, see `server/README.md`. Without them it runs as it was built.
 */
private val updateKey: String? = System.getProperty("overdub.key")
private val updateServer: String? = System.getProperty("overdub.server")

private val settings = Preferences.userRoot().node("at/quickme/overdub/console")

private class Window : Platform {
    override val http = HttpClient(Java)
    override var address by mutableStateOf(settings.get("address", ""))
    override var session by mutableStateOf<String?>(settings.get("session", null))
    override var path by mutableStateOf("/")

    fun connect(address: String, session: String) {
        settings.put("address", address)
        settings.put("session", session)
        this.address = address
        this.session = session
    }

    override fun copy(text: String) =
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)

    override fun signedOut() {
        settings.remove("session")
        session = null
    }

    override fun open(address: String) = Desktop.getDesktop().browse(URI(address))
}

private fun download() {
    updateServer?.let { Updates.download(it) }
}

fun main() {
    if (updateKey != null) {
        val folder = File(System.getProperty("user.home"), ".overdub-console").apply { mkdirs() }
        if (updateServer == null) Updates.start(folder.path, updateKey, OverdubApp)
        else OverdubApp.start(folder.path, updateKey, updateServer)
    }
    val window = Window()
    val barlow =
        FontFamily(Font("barlow-regular.ttf"), Font("barlow-semibold.ttf", FontWeight.SemiBold))
    singleWindowApplication(title = "Overdub") {
        LaunchedEffect(Unit) {
            delay(5.seconds)
            Updates.worked()
            withContext(Dispatchers.IO) { download() }
        }
        if (window.session == null) FirstStart(window, barlow) else Console(window, barlow)
    }
}

/** A browser is already at a server and signs in there. This app has to be told. */
@Composable
private fun FirstStart(window: Window, font: FontFamily) =
    Look(font) {
        var address by remember { mutableStateOf(window.address) }
        var code by remember { mutableStateOf("") }
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            Column(Modifier.widthIn(max = 420.dp), Arrangement.spacedBy(20.dp)) {
                Mark()
                Title("Connect to your server")
                Soft(
                    "Open the server in your browser, click on your name and choose “Use the desktop app”."
                )
                OutlinedTextField(
                    address,
                    { address = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Address") },
                    singleLine = true,
                )
                OutlinedTextField(
                    code,
                    { code = it },
                    Modifier.fillMaxWidth(),
                    label = { Text("Code") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                )
                Action(
                    "Connect",
                    isMain = true,
                    enabled = address.startsWith("http") && code.isNotBlank(),
                ) {
                    window.connect(address.trim().trimEnd('/'), code.trim())
                }
            }
        }
    }
