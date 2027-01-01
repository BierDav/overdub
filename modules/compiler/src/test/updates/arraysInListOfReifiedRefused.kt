// REFUSED: as an Array<Shape>
interface Shape
interface Named
class Square : Shape, Named
inline fun <reified T> first(x: List<Any?>) = (x as List<Array<out T>>).first().size
inline fun <reified T> each(x: List<Any?>): Int { var n = 0; (x as List<Array<out T>>).forEach { n += it.size }; return n }
fun result(): String {
    class Line : Named, Shape
    return "" + first<Shape>(listOf(arrayOf(Square()))) + each<Named>(listOf(arrayOf(Square()))) + arrayOf(Line()).size + "<<a|b>>"
}
