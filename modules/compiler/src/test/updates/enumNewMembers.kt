interface Priced { val price: Int }
<<|interface Same { override fun equals(other: Any?): Boolean; override fun hashCode(): Int; override fun toString(): String; val name: String }
enum class Fruit(override val price: Int) : Priced, Same { APPLE(1), PEAR(5) }
fun same(a: Same, b: Same) = "$a" + (a == b) + (a.hashCode() == b.hashCode()) + a.name>>
class Plain(override val price: Int) : Priced
fun one(p: Priced) = p.price
fun result() = "${one(<<Plain(1)|Fruit.PEAR>>)}<<|${same(Fruit.PEAR, Fruit.PEAR)}>>"
