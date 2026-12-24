import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.window.ComposeViewport
import at.quickme.overdub.console.Console
import at.quickme.overdub.console.Platform
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import kotlinx.browser.window
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

private external fun decodeURIComponent(text: String): String

/** The path is behind the `#`, so that the back button and links to a rollout work. */
private class Browser : Platform {
    override val http = HttpClient(Js)
    override val address = window.location.origin
    private var shown by mutableStateOf(read())

    init {
        window.onhashchange = { shown = read() }
    }

    private fun read() = decodeURIComponent(window.location.hash.removePrefix("#")).ifEmpty { "/" }

    override var path: String
        get() = shown
        set(value) {
            window.location.hash = value
            shown = value
        }

    override fun copy(text: String) {
        window.navigator.clipboard.writeText(text)
    }

    override fun open(address: String) {
        window.location.href = address
    }
}

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val browser = Browser()
    MainScope().launch {
        suspend fun font(name: String, weight: FontWeight) =
            Font(name, browser.http.get("${browser.address}/$name.ttf").readRawBytes(), weight)
        val barlow =
            FontFamily(
                font("barlow-regular", FontWeight.Normal),
                font("barlow-semibold", FontWeight.SemiBold),
            )
        ComposeViewport { Console(browser, barlow) }
    }
}
