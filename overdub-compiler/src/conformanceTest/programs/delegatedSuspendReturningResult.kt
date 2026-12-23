// WITH_STDLIB
// WITH_COROUTINES
import helpers.*
import kotlin.coroutines.*

var saved: Continuation<Unit>? = null

interface Repo {
    suspend fun get(): Result<String>
}

class Real : Repo {
    override suspend fun get(): Result<String> {
        suspendCoroutine<Unit> { saved = it }
        return Result.success("OK")
    }
}

class Wrapped(r: Repo) : Repo by r

var out = "no"

fun box(): String {
    suspend { out = Wrapped(Real()).get().getOrThrow() }.startCoroutine(EmptyContinuation)
    saved!!.resume(Unit)
    return out
}
