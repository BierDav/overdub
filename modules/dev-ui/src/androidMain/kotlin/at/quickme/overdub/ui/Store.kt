package at.quickme.overdub.ui

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.runtime.retain.retain
import androidx.compose.ui.platform.LocalContext

@Composable
internal actual fun rememberServers(scope: String): DevServers {
    val context = LocalContext.current.applicationContext
    // Keep the selected checkout across activity recreation, never across process death.
    // The preference store uses the application context, not the outgoing activity.
    return retain(scope) {
        val prefs = context.getSharedPreferences("overdub-dev", Context.MODE_PRIVATE)
        DevServers(prefs.getString("servers", null).orEmpty()) {
            prefs.edit().putString("servers", it).apply()
        }
    }
}

internal actual fun fingerprint(bytes: ByteArray) =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
