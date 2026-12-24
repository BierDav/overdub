// WITH_STDLIB
// WITH_COROUTINES
import helpers.*
import kotlin.coroutines.*

fun interface P {
    suspend fun get(a: UInt): UInt
}

var out = 0u

suspend fun take(p: P) {
    out = p.get(3u)
}

fun box(): String {
    suspend { take { it + 1u } }.startCoroutine(EmptyContinuation)
    return if (out == 4u) "OK" else "$out"
}
