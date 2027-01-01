// The installed app has the values of `low` and `high` in its code.
val low = <<1|2>>
val high = <<2|1>>
object Conf { val a = <<3|4>>; val b = <<4|3>> }
open class Base(val n: Int)
class C : Base(low * 10 + high)
class D(val n: Int) { constructor() : this(Conf.a * 10 + Conf.b) }
enum class E(val n: Int) { A(low * 10 + high), B(Conf.a * 10 + Conf.b) }
object O : Base(low * 10 + high)
fun f() = low * 10 + high
inline fun g() = Conf.a * 10 + Conf.b
fun result() = "${C().n} ${D().n} ${E.A.n} ${E.B.n} ${O.n} ${f()} ${g()}"
