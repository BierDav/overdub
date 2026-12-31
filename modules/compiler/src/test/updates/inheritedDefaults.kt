open class Page(val id: Int) {
    open fun name(l: List<Int>, s: String = "last " + l.last() + id) = s
    open fun later(n: Int, f: () -> Int = { n + id }) = f()
}
class Home : Page(7) {
    override fun name(l: List<Int>, s: String) = "home $s"
    override fun later(n: Int, f: () -> Int) = f() * 2
}
interface Box<T> { fun put(x: T, y: T = x, n: Int = y.hashCode()): String }
class Ints : Box<Int> { override fun put(x: Int, y: Int, n: Int) = "$x $y $n" }
class Longs : Box<Long> { override fun put(x: Long, y: Long, n: Int) = "$x $y $n" }
abstract class Middle : Page(3)
class Deep : Middle() { override fun name(l: List<Int>, s: String) = "deep $s" }
fun show(l: List<Int>) = Home().name(l) + Deep().name(l)<<| + "!">>
fun later() = Home().later(2) + Page(1).later(2)<<| + 1>>
fun boxes() = Ints().put(4) + Ints().put(4, 5) + Longs().put(6L) + Ints().put(1, n = 9)<<| + "!">>
fun local(x: Int): String { open class A { open fun f(a: Int, b: Int = a + x) = b }
    class B : A() { override fun f(a: Int, b: Int) = b * 2 }
    return "" + B().f(1)<<| + A().f(2)>> }
fun result() = show(listOf(1, 2)) + later() + boxes() + local(5)
