// A return in a lambda leaves an inline function of another module, and something gets in the way.
// MODULE: lib
var log = ""

inline fun <T> closing(fails: Boolean, block: () -> T): T {
    try {
        return block()
    } finally {
        log += "c"
        if (fails) throw IllegalStateException("close")
    }
}

inline fun <T> catching(block: () -> T): T? =
    try {
        block()
    } catch (e: Throwable) {
        log += "e"
        null
    }

inline fun repeating(block: (Int) -> Unit) {
    for (i in 1..3) runCatching { block(i) }
}

// MODULE: main(lib)
// the exception wins, and the next call must not go on with the old return
fun exceptionWins(): String {
    try {
        closing(true) {
            return "returned"
        }
    } catch (e: IllegalStateException) {
        log += e.message
    }
    closing(false) { log += "." }
    return "end"
}

fun nested(): String {
    val inner =
        closing(false) {
            try {
                closing(true) {
                    return "returned"
                }
            } catch (e: IllegalStateException) {
                "caught"
            }
        }
    closing(false) { log += "," }
    return inner
}

// a catch in the inline function does not see the return
fun returnWins(): Int {
    catching {
        return 1
    }
    return 2
}

fun inLoop(): Int {
    var sum = 0
    for (n in 1..3) {
        repeating {
            if (n == 1) continue
            if (it == 3) return sum
            sum += it
        }
        sum += 100
    }
    return sum
}

fun box(): String {
    val result = listOf(exceptionWins(), nested(), returnWins(), inLoop(), log).toString()
    return if (result == "[end, caught, 1, 3, cclose.ccc,c]") "OK" else result
}
