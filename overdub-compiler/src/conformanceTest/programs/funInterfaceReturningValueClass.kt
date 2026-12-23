fun interface P {
    fun get(): Result<String>
}

fun interface Q {
    fun get(a: UInt): UInt
}

fun take(p: P) = p.get().getOrThrow()

fun takeQ(p: Q) = p.get(3u)

fun box(): String {
    val f: () -> Result<String> = { Result.success("OK") }
    val q: (UInt) -> UInt = { it + 1u }
    if (takeQ(q) != 4u || takeQ { it * 2u } != 6u) return "uint"
    return take(P(f)) + take { Result.success("OK") }.drop(2)
}
