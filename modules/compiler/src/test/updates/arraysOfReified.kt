// `check<Named>(x)` names no array, so an array of `Line` only has to be a `Shape[]`.
interface Shape { fun area() = 1 }
interface Named { fun name() = "n" }
class Square : Shape, Named
inline fun <reified T> check(x: Any?) = x is T
inline fun <reified T> both(x: Any?) = check<T>(x) && check<List<T>>(listOf(x))
inline fun <reified T> cast(x: Any?) = x as Array<out T>
inline fun <reified T> through(x: Any?) = cast<T>(x).size
fun old(x: Any?) = "" + check<Shape>(x) + check<Named>(x) + both<Named>(x) + through<Shape>(arrayOf(Square()))
fun result(): String {
    class Line : Shape, Named
    return old(Line()) + through<Shape>(arrayOf(Line())) + cast<Shape>(arrayOf(Line()))[0].area() + "<<a|b>>"
}
