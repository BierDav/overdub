import java.util.*
interface Priced { val price: Int }
enum class Fruit(override val price: Int) : Priced { APPLE(1), PEAR(2), KIWI(3)<<|, FIG(9); override fun toString() = "own$price">> }
fun text(p: Priced) = "$p" + p.hashCode().let { "" } + (p == p)
fun <T : Comparable<T>> top(l: List<T>) = l.maxOrNull()
fun result() = "${Fruit.entries.sortedDescending()} ${TreeSet(Fruit.entries)} ${Fruit.entries.map(::text)} ${top(Fruit.entries)} ${Fruit.KIWI.compareTo(Fruit.APPLE)} ${Fruit.entries.sortedWith(compareByDescending<Fruit> { it }.thenBy { it.name })} ${mapOf(Fruit.PEAR to 1)[Fruit.valueOf("PEAR")]}"
