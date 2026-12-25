@file:Suppress("UNCHECKED_CAST", "unused")

package at.quickme.overdub.templates

import androidx.compose.runtime.*

@ComposeCompilerApi
internal inline fun <T> Composer.cache(invalid: Boolean, block: () -> T): T {
    val v = rememberedValue()
    if (invalid || v === Composer.Empty) {
        val n = block()
        updateRememberedValue(n)
        return n
    }
    return v as T
}
