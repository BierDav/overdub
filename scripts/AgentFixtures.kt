package fixtures

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import at.quickme.overdub.scene.SceneFixture
import greeting
import kotlinx.serialization.json.JsonPrimitive
import paper
import welcome

/** Injected only into the integration test's copy of the counter. */
fun testFixtures() = arrayOf(
    SceneFixture(
        "startup",
        allowCapture = { true },
        queries = mapOf("paper" to { JsonPrimitive(paper.toArgb()) }),
    ) {
        Column {
            BasicText(remember { greeting(1) })
            BasicText("Welcome: $welcome")
        }
    },
    SceneFixture("sensitive", allowCapture = { true }) {
        Column(Modifier.clearAndSetSemantics {}) {
            BasicText("secret", Modifier.semantics { password() })
        }
    },
    SceneFixture("slow", allowCapture = { Thread.sleep(250); true }) {
        BasicText("Ready")
    },
)
