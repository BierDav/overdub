open class A(<<|val more: Int = 1>>) : Comparator<String> { override fun compare(a: String, b: String) = a.length - b.length }
open class B(<<|val less: Int = 1>>) : A() { override fun reversed(): Comparator<String> = super.reversed() }
class C(<<|val both: Int = 1>>) : B(), Runnable { override fun run() {} }
fun old(c: Comparator<String>) = c.reversed().compare("a", "bbb").toString()
fun result() = old(B()) + old(C()) + <<1|2>>
