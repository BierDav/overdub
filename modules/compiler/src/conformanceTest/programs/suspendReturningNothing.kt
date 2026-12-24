// WITH_STDLIB
// WITH_COROUTINES
import helpers.*
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.*

class Success : RuntimeException()

suspend fun suspendThenThrow(): Nothing {
    suspendCoroutineUninterceptedOrReturn<Unit> {
        it.resume(Unit)
        COROUTINE_SUSPENDED
    }
    throw Success()
}

suspend fun foo(x: Int = 1): Nothing = suspendThenThrow()

fun box(): String {
    var c = 0
    suspend {
            try {
                foo()
            } catch (e: Success) {
                c++
            }
            c++
        }
        .startCoroutine(EmptyContinuation)
    return if (c == 2) "OK" else "$c"
}
