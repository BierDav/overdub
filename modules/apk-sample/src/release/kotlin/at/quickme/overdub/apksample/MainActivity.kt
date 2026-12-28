package at.quickme.overdub.apksample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import at.quickme.overdub.android.OverdubTrackBar
import at.quickme.overdub.android.OverdubTrackDialog
import at.quickme.overdub.android.OverdubTrackList
import at.quickme.overdub.android.OverdubUpdateDialog
import at.quickme.overdub.android.rememberApkUpdates
import at.quickme.overdub.android.rememberTracks

/** A release app that switches between Main and branches. See docs/testing.md. */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val build = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        check("crash" !in build) { "This build crashes at the start" }
        // stands for the data of an app, which every switch has to keep
        val data = getSharedPreferences("data", MODE_PRIVATE)
        val starts = data.getInt("starts", 0) + 1
        data.edit().putInt("starts", starts).apply()
        setContent {
            MaterialTheme {
                val updates = rememberApkUpdates()
                val tracks = checkNotNull(rememberTracks())
                Column(Modifier.safeDrawingPadding()) {
                    OverdubTrackBar(tracks, onClick = tracks::refresh)
                    Text("Build $build", style = MaterialTheme.typography.headlineMedium)
                    Text("Start $starts with this data")
                    Button(onClick = { updates.checkForUpdates(manual = true) }) {
                        Text("Check for updates")
                    }
                    OverdubTrackList(tracks)
                }
                OverdubUpdateDialog(updates)
                OverdubTrackDialog(tracks)
            }
        }
    }
}
