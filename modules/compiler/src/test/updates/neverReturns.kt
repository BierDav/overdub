import kotlinx.coroutines.*

class Stop(val n: Int) : Exception("stop $n")

suspend fun later(n: Int): Int { delay(1); return n }

fun fail(n: Int): Nothing = throw Stop(n)

suspend fun failLater(n: Int): Nothing { delay(1); throw Stop(n) }

suspend inline fun <T> retry(times: Int, f: (Int) -> T): T {
    var last: Throwable? = null
    for (i in 0 until times) try { return f(i) } catch (e: IllegalStateException) { last = e }
    throw last!!
}

suspend fun retried(): String {
    val before = later(3)
    val value = retry(4) { if (it < <<2|3>>) error("no") else { yield(); listOf(it) } }
    return "$before $value"
}

suspend fun chosen(n: Int, text: String?): String {
    val before = later(n)
    val a = when (n) { 1 -> fail(n); 2 -> failLater(n); 3 -> awaitCancellation(); else -> listOf(before) }
    val b = text ?: failLater(<<10|20>>)
    yield()
    return "$a $b"
}

/** Only 3 waits forever. A slow computer can need longer than that for each of the others. */
suspend fun tried(n: Int, text: String?) =
    try { withTimeout(if (n == 3) 50 else 30_000) { chosen(n, text) } } catch (e: Exception) { if (e is Stop) e.message else "cancelled" }

fun result() = runBlocking {
    retried() + (0..4).map { tried(it, "x") } + tried(5, null) + comesBack(1) + comesBack(2)
}

suspend fun <T> cast(x: Any?): T { delay(1); @Suppress("UNCHECKED_CAST") return x as T }

/** Native code throws where the call comes back. */
suspend fun comesBack(n: Int): String {
    val list = listOf(later(n))
    val text: String = try { if (n > 1) "ok" else cast<Nothing>("bad") } catch (e: RuntimeException) { "thrown" }
    return "$text $list"
}
