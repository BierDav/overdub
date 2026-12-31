interface Shape { fun name() = "shape" }
interface Round : Shape
open class Base { open fun id() = "base" }
class A : Round, Shape { override fun name() = "a" + super<Shape>.name() + <<1|2>> }
class B(<<|val more: Int = 1>>) : Base(), Round, Shape { override fun name() = "b" + super<Shape>.name() + id() }
interface Box<T> { fun get(): T; fun show(x: T): String = "box" + x + get() }
interface IntBox : Box<Int> { override fun get(): Int = 7 }
class C : IntBox, Box<Int> { override fun show(x: Int) = "c" + super<Box>.show(x) + <<1|2>> }
<<|class New : IntBox, Box<Int> { override fun show(x: Int) = "new" + super<Box>.show(x) }>>
fun old(b: Box<Int>) = b.show(b.get())
fun result() = A().name() + B().name() + old(C())<<| + old(New())>>
