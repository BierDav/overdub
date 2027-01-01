// The JVM knows `Array<Mode>` as `Mode[]`, and an update cannot make one. So whatever has such an
// array comes along, although its own code is the same.
enum class Mode { A, B<<|, C>> }
class Item(val id: Int<<|, val at: Int = 7>>)
class Page(val all: Array<Mode>, val some: Array<Mode?>?, val nested: Array<Array<Mode>>)
class Late { var all: Array<out Mode>? = null; lateinit var items: Array<Item> }
class Few(vararg val all: Mode)
open class Base(val all: Array<Mode>)
class Sub : Base(arrayOf(Mode.A))
data class Both(val all: Array<Mode>, val n: Int)
interface Counts { fun count(a: Array<Mode>): Int }
class Counter : Counts { override fun count(a: Array<Mode>) = a.size }
class OnlyMode<T : Mode>(val all: Array<T>)
val start: Array<Mode> = arrayOf(Mode.B)
fun late() = Late().also { it.all = Mode.values(); it.items = arrayOf(Item(1)) }
fun result() = listOf(Page(arrayOf(Mode.A), arrayOfNulls(2), arrayOf(Mode.values())).let { "${it.all[0]}${it.some!!.size}${it.nested[0].size}" },
 late().let { "${it.all!!.size}${it.items[0].id}<<|${it.items[0].at}>>" }, Few(Mode.A, *Mode.values()).all.size, Sub().all[0], Both(Mode.values(), 1).copy(n = 2).all.size,
 (Counter() as Counts).count(Array(3) { Mode.A }), OnlyMode(Mode.values()).all.size, start[0]).toString()
