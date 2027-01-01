// The JVM passes `vararg more: T` as a `Shape[]`, also if a call leaves it out or has only a `T`.
interface Shape { fun area(): Int }
data class Square(val a: Int) : Shape { override fun area() = a * a }
abstract class Named { abstract val name: String }
class Dot(override val name: String) : Named(), Shape { override fun area() = 1 }
fun <T : Shape> total(first: T, vararg more: T) = first.area() + more.sumOf { it.area() }
fun <T : Comparable<T>> biggest(first: T, vararg more: T) = more.fold(first) { x, y -> maxOf(x, y) }
open class Group<T : Shape>(val first: T, vararg val more: T) { open fun sum() = total(first, *more) }
inline fun <T : Shape> each(first: T, vararg more: T, f: (Int) -> Int) = f(total(first, *more))
fun <T : Shape> own(x: T, vararg all: T) =
    listOf(total(x), total(x, x), total(x, *all), total(x, x, *all), each(x) { it + <<1|2>> })
fun make(): Group<Square> =
    <<Group(Square(2), Square(1))|object : Group<Square>(Square(3)) { override fun sum() = super.sum() * 2 }>>
fun bounds() = "${total(Square(<<2|3>>))} ${Group(Square(<<2|3>>)).sum()} ${make().sum()} ${biggest(<<1|2>>)} " +
    "${biggest("<<a|b>>")} ${own(Square(2))} ${own(Square(2), Square(1))}"
// What the call says counts as well: an override takes a `String[]`.
interface Sink<T> { fun put(vararg x: T): Int }
class Texts : Sink<String> { override fun put(vararg x: String) = x.size + 10 }
fun sink(): Sink<String> = Texts()
fun <T> all(vararg a: T): Array<out T> = a
fun count(a: Array<out String>) = a.size
fun <T> both(first: T, vararg more: T) where T : Shape, T : Named = first.name + first.area() + more.size
fun said() = "${sink().put()} ${count(all<String>())} ${all<IntArray>().size} ${both(Dot("<<a|b>>"))}"
// `listOf` takes any array, whatever the bounds are.
fun <T : Enum<T>> sorted(a: T, b: T) = listOf(a, b).sorted().toString() + <<1|2>>
fun <T : () -> Int> calls(a: T, b: T) = listOf(a, b).sumOf { it() } + <<1|2>>
fun <T> clamp(x: T, lo: T, hi: T) where T : Comparable<T>, T : Number = "<<a|b>>" + listOf(x, lo, hi).sorted()[1]
fun lists() = sorted(DeprecationLevel.ERROR, DeprecationLevel.WARNING) + calls({ 1 }, { 2 }) + clamp(5, 2, 4)
fun result() = bounds() + said() + lists()
