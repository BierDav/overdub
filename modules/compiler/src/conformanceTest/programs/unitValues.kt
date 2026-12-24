object P {
    val u = Unit
    val v: Unit
        get() {}

    fun w() {}
}

fun <T> id(t: T): T = t

fun box(): String = if (P.u != P.v || id(P.w()) != Unit) "Fail ${P.u} ${P.v}" else "OK"
