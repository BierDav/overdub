@file:Suppress("unused")

// Like Stdlib.kt, only for modules that use kotlinx.coroutines.
package at.quickme.overdub.templates

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore

internal suspend inline fun <T> Mutex.withLock(
    owner: Any? = null,
    action: () -> T,
): T {
    lock(owner)
    try {
        return action()
    } finally {
        unlock(owner)
    }
}

internal suspend inline fun <E> ReceiveChannel<E>.consumeEach(
    action: (E) -> Unit
) {
    var cause: Throwable? = null
    try {
        for (e in this) action(e)
    } catch (e: Throwable) {
        cause = e
        throw e
    } finally {
        cancel(
            cause?.let {
                it as? CancellationException
                    ?: CancellationException(
                        "Channel was consumed, consumer had failed",
                        it,
                    )
            }
        )
    }
}

internal suspend inline fun <T> Semaphore.withPermit(action: () -> T): T {
    acquire()
    try {
        return action()
    } finally {
        release()
    }
}
