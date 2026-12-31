open class A(<<|val more: Int = 1>>) : java.util.Comparator<String> { override fun compare(a: String, b: String) = a.length - b.length + <<0|1>>
  override fun reversed(): java.util.Comparator<String> = super.reversed() }
class B(<<|val less: Int = 1>>) : A(), java.util.function.Supplier<Int> { override fun get() = <<3|4>> }
fun result() = "" + A().reversed().compare("a", "bbb") + B().reversed().compare("a", "bbb") + B().get()
