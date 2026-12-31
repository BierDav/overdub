interface Priced { val price: Int }
<<|enum class Fruit(override val price: Int) : Priced { APPLE(1), PEAR(5) }>>
class Plain(override val price: Int) : Priced
enum class Old : Priced { X { override val price = 3 } }
fun one(p: Priced) = p.price
fun result() = "${one(<<Plain(1)|Fruit.PEAR>>)}"
