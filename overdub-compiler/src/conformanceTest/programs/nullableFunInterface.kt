fun interface Click {
    fun click(): String
}

fun run(c: Click?): String = c?.click() ?: "none"

fun box(): String {
    val f: (() -> String)? = null
    val g: (() -> String)? = { "OK" }
    return if (run(f) == "none") run(g) else "fail"
}
