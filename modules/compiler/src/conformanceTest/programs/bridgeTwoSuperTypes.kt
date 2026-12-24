// Two super types whose members look the same without their type arguments. An interface overrides
// only one of them, so a class for it needs one method for each.

interface One<in I : Any, out O : Any> {
    fun parse(from: I): O
}

interface Many<in I : Any, out O : Any> {
    fun parse(from: I): Collection<O>
}

interface Both<T : Any> : One<Int, T>, Many<String, T> {
    override fun parse(from: String): Collection<T> = emptyList()
}

fun <T : Any> one(from: One<Int, T>) = from.parse(1)

fun <T : Any> many(from: Many<String, T>) = from.parse("x")

fun box(): String {
    val inherits =
        object : Both<String> {
            override fun parse(from: Int) = "one $from"
        }
    if (one(inherits) != "one 1") return "one: ${one(inherits)}"
    if (many(inherits).isNotEmpty()) return "many: ${many(inherits)}"
    val overrides =
        object : Both<String> {
            override fun parse(from: Int) = "one $from"

            override fun parse(from: String) = listOf("many $from")
        }
    if (one(overrides) != "one 1") return "one: ${one(overrides)}"
    if (many(overrides) != listOf("many x")) return "many: ${many(overrides)}"
    return "OK"
}
