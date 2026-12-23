package at.quickme.overdub.counter

import App
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import at.quickme.overdub.app.OverdubApp
import at.quickme.overdub.dev.OverdubDev

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { OverdubDev(OverdubApp) { App() } }
    }
}
