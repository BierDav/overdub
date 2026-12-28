import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LocalLifecycleOwner
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.DevTools
import at.quickme.overdub.dev.OverdubDev
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.JsonPrimitive

// The connection belongs to this process. A new Activity may attach to it after rotation.
private var tools by mutableStateOf<DevTools?>(null)
private val lifecycle = MutableStateFlow("created")

@Composable
fun Preview(platform: String) {
    val session = tools
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, session) {
        owner.lifecycle.currentStateFlow.collect { state ->
            lifecycle.value = state.name
            session?.lifecycle(state.name)
        }
    }
    Column(Modifier.fillMaxSize().background(paper).safeDrawingPadding()) {
        if (session == null) {
            Pairing(platform)
        } else {
            val status by session.status.collectAsState()
            Action("Diagnostics $status · Disconnect") {
                session.close()
                tools = null
            }
        }
        Box(Modifier.drawWithContent {
            drawContent()
            session?.rendered()
        }) {
            OverdubDev(OverdubApp, OverdubApp.devServer, {}, session) { App() }
        }
    }
}

@Composable
private fun Pairing(platform: String) {
    var entering by remember { mutableStateOf(false) }
    if (!entering) {
        Action("Pair diagnostics") { entering = true }
        return
    }
    val code = rememberTextFieldState()
    Column(Modifier.padding(16.dp)) {
        BasicText("Use the one-time code from this build’s dev host.")
        BasicTextField(
            code,
            Modifier.testTag("code").padding(top = 12.dp).fillMaxWidth()
                .background(Color.White).padding(12.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Action("Cancel") { entering = false }
            if (code.text.toString().trim().length == 36) {
                Action("Connect") {
                    tools = DevTools(
                        OverdubApp,
                        code.text.toString().trim(),
                        platform,
                        queries = mapOf("lifecycle" to { JsonPrimitive(lifecycle.value) }),
                    )
                }
            }
        }
    }
}

@Composable
private fun Action(text: String, onClick: () -> Unit) {
    BasicText(text, Modifier.clickable(onClick = onClick).padding(16.dp), TextStyle(ink, 15.sp))
}
