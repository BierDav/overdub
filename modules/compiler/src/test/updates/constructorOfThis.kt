// What calls the changed constructor is the same in both versions, and native code runs all of it.
open class Base(val n: Int)
val log = ArrayList<String>()
class K(a: Int) : Base(a * <<1|3>>) {
    var x = a + 1
    init { log += "i$n" }
    constructor() : this(2)
    constructor(a: Int, b: Int) : this(a + b) { x += b; log += "two" }
    constructor(s: String) : this(s.length, 1) { log += s }
    companion object { fun of(s: String) = K(s) }
}
class Problem(text: String) : Exception("<<old|new>>: $text") { constructor() : this("none") }
val make: (Int, Int) -> K = ::K
fun constructors() = "${K().n} ${K.of("abc").x} ${K(1, 2).n} ${make(2, 3).n} $log ${Problem().message}"
enum class Kind(val k: K) { A(K(1)), B(K()) { override fun toString() = "b" } }
open class Holder(val k: K) { constructor() : this(K(4)) }
object One : Holder(K(5))
class Row : Holder()
open class Page(val k: K = K(6))
class Home : Page()
class Late(val f: () -> K) { constructor() : this({ K(7) }) }
class Q { companion object : Holder(K(8)) }
// Compose has a function and an annotation of these names that only take notes.
fun sourceInformation(k: K) = k
enum class Noted(val k: K) { A(sourceInformation(K(9))), B(K("FunctionKeyMeta(<<a|bb>>")) }
fun uses() = listOf(Kind.A.k, Kind.B.k, Holder().k, One.k, Row().k, Page().k, Home().k, Late().f(), Q.k, Noted.A.k, Noted.B.k).map { it.n }
fun result() = constructors() + uses()
