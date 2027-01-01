// REFUSED: as an Array<Shape>, which App.kt:15 has
// One array cannot be a `Shape[]` for `all<Shape>` and a `Named[]` for `named`. Only `through`, which
// `all` calls, and the default value of `size` say that there are arrays.
interface Shape
interface Named
class Square : Shape, Named
inline fun <reified T> through(x: Any?) = (x as Array<out T>).size
inline fun <reified T> all(x: Any?) = through<T>(x)
inline fun <reified T> size(x: Any?, n: Int = (x as Array<out T>).size) = n
fun shapes(x: Any?) = all<Shape>(x)
fun named(x: Any?) = size<Named>(x)
fun result(): String {
    class Line : Named, Shape
    return "" + shapes(arrayOf(Square())) + named(arrayOf(Square())) + arrayOf(Line()).size + "<<a|b>>"
}
