import kotlin.reflect.KProperty

class Named(val name: String) {
    operator fun getValue(owner: Any?, p: KProperty<*>) = name
}

private val Int.s by Named("a")
private val String.s by Named("b")
private val Long.s by Named("c")
private val Double.s by Named("d")

fun box(): String = if (1.s + "".s + 1L.s + 1.0.s == "abcd") "OK" else "fail"
