package at.quickme.overdub.ui

import androidx.compose.runtime.*
import java.util.prefs.Preferences

@Composable
internal actual fun rememberServers(scope: String) =
    remember(scope) {
        val prefs = Preferences.userRoot().node("at/quickme/overdub/dev")
        val key = fingerprint(scope.encodeToByteArray())
        DevServers(prefs.get(key, "")) { prefs.put(key, it) }
    }

internal actual fun fingerprint(bytes: ByteArray) =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
