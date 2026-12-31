interface I : Comparator<String>
class X : I {
    override fun compare(a: String, b: String) = a.length - b.length
    override fun reversed(): Comparator<String> = super.reversed()
}
open class Y(<<|val more: Int = 1>>) : Comparator<String> {
    override fun compare(a: String, b: String) = b.length - a.length
    override fun reversed(): Comparator<String> = super.reversed()
}
class Z(<<|val less: Int = 1>>) : Y(), java.util.function.Supplier<Int> { override fun get() = 5 }
fun old(c: Comparator<String>) = c.reversed().compare("a", "bbb").toString()
fun result() = old(X()) + old(Y()) + old(Z()) + <<1|2>>
