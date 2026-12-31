package observer

import App
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.DevTools
import at.quickme.overdub.dev.OverdubDev
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive

/** Headless test peer. Without a code it is not paired, only hot reload runs. Input simulates the OS pausing the UI, never the tools connection. */
fun main() = runBlocking {
    val active = MutableStateFlow(true)
    val tools = readln().takeIf { it.isNotEmpty() }?.let { code ->
        DevTools(
            OverdubApp, code, "desktop",
            queries = mapOf("active" to { JsonPrimitive(active.value) }),
        )
    }
    val scene = ImageComposeScene(390, 844, Density(1f), coroutineContext) {
        OverdubDev(OverdubApp, OverdubApp.devServer, {}, tools) { App() }
    }
    val commands = launch(Dispatchers.IO) {
        while (true) {
            val command = readlnOrNull() ?: break
            active.value = command == "resume"
            tools?.lifecycle(if (active.value) "visible" else "hidden")
        }
    }
    tools?.lifecycle("visible")
    tools?.failure(IllegalStateException("redact-this-message"))
    try {
        while (commands.isActive) {
            if (active.value) {
                scene.render(System.nanoTime()).close()
                tools?.rendered()
            }
            delay(20)
        }
    } finally {
        scene.close()
        tools?.close()
    }
}
