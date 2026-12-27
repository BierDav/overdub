package at.quickme.overdub.apksample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import at.quickme.overdub.android.OverdubUpdateDialog
import at.quickme.overdub.android.rememberApkUpdates

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        setContent {
            MaterialTheme {
                val updates = rememberApkUpdates()
                Column(Modifier.padding(40.dp)) {
                    Text("Overdub", style = MaterialTheme.typography.headlineLarge)
                    Text("Development build $version")
                    Button(onClick = { updates.checkForUpdates(manual = true) }) {
                        Text("Check for updates")
                    }
                    OverdubUpdateDialog(updates)
                }
            }
        }
    }
}
