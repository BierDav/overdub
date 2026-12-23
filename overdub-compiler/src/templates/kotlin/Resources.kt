@file:OptIn(ExperimentalResourceApi::class, InternalResourceApi::class)

package at.quickme.overdub.templates

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.InternalResourceApi
import org.jetbrains.compose.resources.ResourceItem
import org.jetbrains.compose.resources.ResourceReader

/**
 * Compose keeps every text it has loaded, under its path and position. A text of a patch is loaded
 * once from the patch, so that Compose never looks for its file.
 */
internal fun keepText(path: String, offset: Long, size: Long, record: ByteArray) {
    val reader =
        object : ResourceReader {
            override suspend fun read(path: String) = record

            override suspend fun readPart(path: String, offset: Long, size: Long) = record

            override fun getUri(path: String) = path
        }
    val load: suspend () -> Unit = {
        loadText(ResourceItem(emptySet(), path, offset, size), reader)
    }
    // a failure stays in the cache and shows up where the text is used
    load.startCoroutine(Continuation(EmptyCoroutineContext) {})
}

/** The compiler plugin lets this call the function of Compose, which is not public. */
@Suppress("UNUSED_PARAMETER", "RedundantSuspendModifier", "EmptyFunctionBlock")
internal suspend fun loadText(item: ResourceItem, reader: ResourceReader) {}
