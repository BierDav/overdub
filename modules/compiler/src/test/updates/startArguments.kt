@JvmInline value class Id(val n: Int)
var log = ""
fun note(x: String): String { log += x; return x }
open class Base(val base: String) { open fun late() = "" }
class Wide(val a: Int, b: Long, c: Double, d: Char, val id: Id, e: String?, f: Boolean = true, vararg g: Int) : Base("b$a") {
    val first = <<note("1") + a|note("one") + a + b + e>>
    var second = first + b
    init { <<note("i")|note("I$f${g.size}")>> }
    val third: Any = <<listOf(c, d)|listOf(d, c, id.n, second)>>
    val fourth by lazy { <<note("l")|note("L") + e>> }
    init { note("end") }
    constructor(a: Int) : this(a, 2, 3.0, 'd', Id(a), null, false, 1, 2) { <<note("s")|note("S")>> }
    override fun late() = "$first $second $third $fourth $base"
}
// these two share the arguments: many parameters, and start values that call no code of the app
class Plain(val a: Int, b: Long, c: Double, d: Char, val id: Id, e: String?, f: Boolean = true, vararg g: Int) : Base("p$a") {
    val first = <<1 + a|"one".length + a + g.size>>
    var second = first + b
    val third: Any = <<listOf(c, d)|listOf(d, c, id.n, second)>>
    val fourth = "$first$e"
    init { <<second += 1|second = second * 2 + b>> }
    val fifth = second
    val sixth = <<a|a + 1>>
    val seventh = f.toString()
    constructor(a: Int) : this(a, 2, 3.0, 'd', Id(a), null, false, 1, 2) { <<second++|second -= 5>> }
    override fun late() = "$first $second $third $fourth $fifth $sixth $seventh $base"
}
class Stops(val a: Int, val b: Int, c: Int, d: Int, e: Int, f: Int) {
    val one = a + c
    val two = 10 / <<(a + 1)|a>>
    val three = d
    val four = e
    val five = <<f|b>>
}
class Failing(val a: Int, val b: Int) {
    val one = note("f1")
    val two = 10 / <<(a + 1)|a>>
    val three = note("f3")
}
data class Row(val a: Int, val b: Long, var c: String, val d: Id = Id(4)) { val sum = <<a + b|a - b>>; val text = "$c${d.n}" }
enum class Kind(val a: Int, val b: String) { X(1, "x"), Y(2, "y"); val text = <<b + a|a.toString() + b>>; val more = text + "!" }
class Outer(val a: Int, b: Int) { val x = <<a|b>>; inner class In(c: Int, d: Int) { val y = <<c + a|d + a>>; val z = c } ; val i = In(b, 5) }
fun failing() = try { Failing(0, 1).two.toString() } catch (e: ArithmeticException) { "failed" }
fun stops(a: Int) = try { Stops(a, 1, 2, 3, 4, 5).run { "$one $two $five" } } catch (e: ArithmeticException) { "stopped" }
fun result(): String = Plain(1).late() + Plain(5, 6, 7.0, 'x', Id(8), "e").late() + stops(0) + stops(1) + Wide(1).late() + Wide(5, 6, 7.0, 'x', Id(8), "e").late() + failing() + Row(1, 2, "c").let { "$it${it.sum}${it.text}" } + Kind.entries.map { it.text + it.more } + Outer(3, 4).i.y + Outer(3, 4).x + log
