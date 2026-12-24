import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import counter.resources.Res
import counter.resources.logo
import org.jetbrains.compose.resources.painterResource

val ink = Color(0xFF17142B)
val paper = Color(0xFFFFF1DD)
val accent = Color(0xFFF2452F)

fun greeting(taps: Int) =
    when (taps) {
        0 -> "Not a single tap"
        1 -> "One tap"
        else -> "$taps taps"
    }

@Composable
fun App() {
    var taps by remember { mutableIntStateOf(0) }
    Column(
        Modifier.fillMaxSize().background(paper).padding(32.dp),
        Arrangement.spacedBy(24.dp, Alignment.CenterVertically),
        Alignment.CenterHorizontally,
    ) {
        Image(painterResource(Res.drawable.logo), contentDescription = null)
        BasicText(greeting(taps), style = TextStyle(ink, 28.sp))
        Button("Tap me") { taps++ }
    }
}

@Composable
fun Button(text: String, onClick: () -> Unit) {
    BasicText(
        text,
        Modifier.clip(RoundedCornerShape(12.dp))
            .background(accent)
            .clickable(onClick = onClick)
            .padding(24.dp, 12.dp),
        TextStyle(Color.White, 20.sp),
    )
}
