interface Shape { fun name() = "shape" }
interface Round : Shape { override fun name() = "round" }
open class A(<<|val more: Int = 1>>) : Shape { override fun name() = "a" + super.name() + <<1|2>> }
class B(<<|val less: Int = 1>>) : A(), Round { override fun name() = super<A>.name() + super<Round>.name() }
class Known : Round { override fun name() = "known" + super<Round>.name() }
fun old(s: Shape) = s.name()
fun result() = old(A()) + old(B()) + old(Known())
