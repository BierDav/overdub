@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package at.quickme.overdub.ui

import androidx.compose.runtime.*
import kotlinx.cinterop.*
import platform.Foundation.NSUserDefaults

@Composable
internal actual fun rememberServers(scope: String) =
    remember(scope) {
        val defaults = NSUserDefaults.standardUserDefaults
        val key = "overdub.dev.servers"
        DevServers(defaults.stringForKey(key).orEmpty()) { defaults.setObject(it, forKey = key) }
    }

internal actual fun fingerprint(bytes: ByteArray): String {
    val result = ByteArray(32)
    result.usePinned { out ->
        bytes.usePinned { input ->
            platform.CoreCrypto.CC_SHA256(
                if (bytes.isEmpty()) null else input.addressOf(0),
                bytes.size.toUInt(),
                out.addressOf(0).reinterpret(),
            )
        }
    }
    return result.toHexString()
}
