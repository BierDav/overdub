// REFUSED: the interface Shape comes before the class Named
// The JVM takes a `Named[]` here, but what calls it for an update takes a `Shape[]`.
interface Shape { fun area(): Int }
abstract class Named { abstract val name: String }
class Dot(override val name: String) : Named(), Shape { override fun area() = 1 }
fun <T> both(first: T, vararg more: T) where T : Shape, T : Named = first.name + first.area() + more.size
fun <T> twice(x: T) where T : Shape, T : Named = both(x, x) + <<1|2>>
fun result() = twice(Dot("a"))
