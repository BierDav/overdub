// WITH_STDLIB
// WITH_COROUTINES
import helpers.*
import kotlin.coroutines.*

fun interface P {
    suspend fun get(): Result<String>
}

var out = "no"

suspend fun take(p: P) {
    out = p.get().getOrThrow()
}

fun box(): String {
    suspend { take { Result.success("OK") } }.startCoroutine(EmptyContinuation)
    return out
}
