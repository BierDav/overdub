@file:OptIn(ExperimentalForeignApi::class, ExperimentalNativeApi::class)

package at.quickme.overdub.dev

import at.quickme.overdub.dev.iroh.overdub_iroh_ask
import at.quickme.overdub.dev.iroh.overdub_iroh_bind
import at.quickme.overdub.dev.iroh.overdub_iroh_close_connection
import at.quickme.overdub.dev.iroh.overdub_iroh_close_endpoint
import at.quickme.overdub.dev.iroh.overdub_iroh_connect
import at.quickme.overdub.dev.iroh.overdub_iroh_done
import at.quickme.overdub.dev.iroh.overdub_iroh_read
import at.quickme.overdub.dev.iroh.overdub_iroh_release
import kotlin.coroutines.resumeWithException
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.createCleaner
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine

/** iroh for Apple is written in Swift. Shim.swift makes functions of C out of it. */
internal actual class Iroh {
    private var endpoint: SwiftObject? = null

    actual suspend fun connect(key: String, address: String, protocol: String): Connected {
        val endpoint = endpoint ?: call(::overdub_iroh_bind).kept().also { endpoint = it }
        val connection = call { context, done ->
            overdub_iroh_connect(endpoint.pointer, key, address, protocol, context, done)
        }
        return Connected(connection.kept())
    }

    actual fun close() {
        endpoint?.let { overdub_iroh_close_endpoint(it.pointer) }
    }
}

internal actual class Connected(private val connection: SwiftObject) {
    actual suspend fun ask(question: ByteArray): Reply {
        val stream = call { context, done ->
            question.usePinned {
                val bytes = it.addressOf(0).reinterpret<kotlinx.cinterop.UByteVar>()
                overdub_iroh_ask(
                    connection.pointer,
                    bytes,
                    question.size.toLong(),
                    context,
                    done,
                )
            }
        }
        return Reply(stream.kept())
    }

    actual fun close() = overdub_iroh_close_connection(connection.pointer)
}

internal actual class Reply(private val stream: SwiftObject) {
    actual suspend fun read(): ByteArray = call { context, done ->
        overdub_iroh_read(stream.pointer, context, done)
    }
        .bytes
}

/** Swift keeps the object as long as Kotlin has this. */
internal class SwiftObject(val pointer: COpaquePointer) {
    @Suppress("unused") private val cleaner = createCleaner(pointer) { overdub_iroh_release(it) }
}

private class Result(val thing: SwiftObject?, val bytes: ByteArray) {
    fun kept() = checkNotNull(thing)
}

private suspend fun call(start: (COpaquePointer, overdub_iroh_done) -> Unit): Result =
    suspendCancellableCoroutine { waiting ->
        start(StableRef.create(waiting).asCPointer(), done)
    }

/** Swift calls it once for every [call], from a thread of its own. */
private val done: overdub_iroh_done = staticCFunction { context, thing, bytes, size, error ->
    val reference = context!!.asStableRef<CancellableContinuation<Result>>()
    val waiting = reference.get()
    reference.dispose()
    if (error != null) waiting.resumeWithException(Gone(error.toKString()))
    else {
        val answer =
            Result(thing?.let(::SwiftObject), bytes?.readBytes(size.toInt()) ?: ByteArray(0))
        // Nobody may wait for it any more. Then the object goes away with the garbage.
        waiting.resume(answer) { _, _, _ -> }
    }
}

internal actual fun whyNoIroh(): String? = null
