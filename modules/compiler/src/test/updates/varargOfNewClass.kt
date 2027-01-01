// `vararg all: T` with a class that only the update has, also without values: native code takes the
// array as a `Shape[]`.
interface Shape { fun area(): Int }
class Square(val a: Int) : Shape { override fun area() = a * a }
<<|class Line(val a: Int) : Shape { override fun area() = a * 3 }>>
fun <T> many(vararg all: T): Any? = all
fun <T : Shape> shapes(vararg all: T): Any? = all
fun <T : Shape> total(first: T, vararg more: T): Int = first.area() + more.sumOf { it.area() }
inline fun <T> quick(vararg all: T): Any? = all
fun open(x: Any?) = (x as Array<out Shape>).sumOf { it.area() } + x.size * 100
fun old() = open(many(Square(1))) + open(shapes<Square>()) + total(Square(2)) + open(quick<Square>())
fun result() = "${old()} " + <<0|listOf(
    open(many<Line>()), open(shapes<Line>()), open(quick<Line>()), total(Line(1)),
    open(many(Line(1))), open(shapes(Line(1), Line(2))), open(quick(Line(3))), total(Line(1), Line(2)),
)>>
