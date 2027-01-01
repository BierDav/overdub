// Two references to one function are equal if both are adapted to their function type in the same
// way, wherever they are. Kotlin 2.4 puts a local function around each of them.

class V {
    fun nothing() {}

    fun result(): String = "r"

    fun defaults(a: String = "a", b: String = "b"): String = a + b

    fun all(vararg s: String): String = s.joinToString()
}

class Box(val n: Int = 1)

fun interface Handler {
    fun on()
}

fun unit(f: () -> Unit): Any = f

fun unitOf(f: (V) -> Unit): Any = f

fun suspending(f: suspend () -> Unit): Any = f

fun none(f: () -> String): Any = f

fun noneOf(f: (V) -> String): Any = f

fun one(f: (String) -> String): Any = f

fun oneOf(f: (V, String) -> String): Any = f

fun two(f: (String, String) -> String): Any = f

fun array(f: (Array<String>) -> String): Any = f

fun box(f: () -> Box): Any = f

fun handler(f: Handler): Any = f

fun here(v: V): List<Any> =
    listOf(
        unit(v::nothing),
        unit(v::result),
        unitOf(V::result),
        suspending(v::nothing),
        suspending(v::result),
        none(v::result),
        none(v::defaults),
        noneOf(V::defaults),
        one(v::defaults),
        oneOf(V::defaults),
        two(v::defaults),
        none(v::all),
        one(v::all),
        two(v::all),
        array(v::all),
        box(::Box),
        unit(::Box),
        handler(v::result),
    )

fun there(v: V): List<Any> =
    listOf(
        unit(v::nothing),
        unit(v::result),
        unitOf(V::result),
        suspending(v::nothing),
        suspending(v::result),
        none(v::result),
        none(v::defaults),
        noneOf(V::defaults),
        one(v::defaults),
        oneOf(V::defaults),
        two(v::defaults),
        none(v::all),
        one(v::all),
        two(v::all),
        array(v::all),
        box(::Box),
        unit(::Box),
        handler(v::result),
    )

fun box(): String {
    val v = V()
    val a = here(v)
    val b = there(v)
    for (i in a.indices) for (j in b.indices) {
        if ((a[i] == b[j]) != (i == j)) return "$i and $j: ${a[i] == b[j]}"
        if (i == j && a[i].hashCode() != b[j].hashCode()) return "hash of $i"
    }
    val other = there(V())
    // what belongs to no object does not care about another one
    val free = listOf(2, 7, 9, 15, 16)
    for (i in a.indices) if ((a[i] == other[i]) != (i in free)) return "$i of another object"
    return "OK"
}
