@file:OptIn(ExperimentalForeignApi::class)

package at.quickme.overdub.dev

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.Foundation.NSData
import platform.Foundation.NSDataReadingUncached
import platform.Foundation.NSURL
import platform.Foundation.dataWithContentsOfURL
import platform.posix.memcpy

internal actual fun fetch(url: String): ByteArray? {
    val data =
        NSData.dataWithContentsOfURL(NSURL(string = url), NSDataReadingUncached, null)
            ?: return null
    val bytes = ByteArray(data.length.toInt())
    if (bytes.isNotEmpty()) bytes.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) }
    return bytes
}
