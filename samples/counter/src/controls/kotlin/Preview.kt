import androidx.compose.runtime.Composable
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.ui.OverdubDevFrame

@Composable
fun Preview(platform: String) {
    OverdubDevFrame(OverdubApp) { App() }
}
