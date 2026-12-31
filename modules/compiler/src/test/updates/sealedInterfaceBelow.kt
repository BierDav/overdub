sealed interface Shape { fun name() = "shape" }
interface Round : Shape
open class A : Shape { override fun name() = "a" + super.name() }
<<|class New : Round { override fun name() = "new" }>>
fun old(s: Shape) = s.name()
fun result() = old(A()) <<|+ old(New())>>
