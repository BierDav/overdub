import androidx.compose.runtime.Composable
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev

@Composable
fun Preview(platform: String) {
    OverdubDev(OverdubApp) { App() }
}
