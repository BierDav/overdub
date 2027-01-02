// The compiler makes the function behind `::Handler` itself. Two of them are equal wherever they
// are, also if only their types differ.

fun interface Handler {
    fun on()
}

fun interface Other {
    fun on()
}

fun interface Get<T> {
    fun get(): T
}

fun interface Ask {
    suspend fun ask(): String
}

object Outer {
    fun interface Handler {
        fun on()
    }
}

fun handler(f: (() -> Unit) -> Handler): Any = f

fun handlerAsAny(f: (() -> Unit) -> Any): Any = f

fun other(f: (() -> Unit) -> Other): Any = f

fun text(f: (() -> String) -> Get<String>): Any = f

fun number(f: (() -> Int) -> Get<Int>): Any = f

fun ask(f: (suspend () -> String) -> Ask): Any = f

fun nested(f: (() -> Unit) -> Outer.Handler): Any = f

class Here {
    fun all(): List<Any> =
        listOf(handler(::Handler), other(::Other), text(::Get), ask(::Ask), nested(Outer::Handler))
}

class There {
    val reversed =
        listOf(
            nested(Outer::Handler),
            ask(::Ask),
            number(::Get),
            other(::Other),
            handlerAsAny(::Handler),
        )

    fun all(): List<Any> = reversed.reversed()
}

fun box(): String {
    val a = Here().all()
    val b = There().all()
    for (i in a.indices) for (j in b.indices) {
        if ((a[i] == b[j]) != (i == j)) return "$i and $j: ${a[i] == b[j]}"
        if (i == j && a[i].hashCode() != b[j].hashCode()) return "hash of $i"
    }
    if (setOf(handler(::Handler), handler(::Handler)).size != 1) return "twice"
    return "OK"
}
