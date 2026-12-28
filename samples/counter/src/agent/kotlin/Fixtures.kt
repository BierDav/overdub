package fixtures

import App
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.scene.SceneFixture
import at.quickme.overdub.scene.runScene
import kotlinx.serialization.json.JsonPrimitive

fun main(args: Array<String>) {
    var text by mutableStateOf("")
    var failed by mutableStateOf(false)
    runScene(
        args, OverdubApp,
        SceneFixture("counter", allowCapture = { true }) { App() },
        SceneFixture(
            "form",
            resource = "example-test-account",
            allowCapture = { true },
            queries = mapOf("length" to { JsonPrimitive(text.length) }),
            actions = mapOf("fail" to { args ->
                require(args.isEmpty())
                failed = true
            }),
        ) {
            Column(Modifier.testTag("list").verticalScroll(rememberScrollState())) {
                BasicTextField(text, { text = it }, Modifier.testTag("name"))
                if (failed) BasicText("Request failed")
                repeat(100) { BasicText("Row $it") }
            }
        },
    )
}
