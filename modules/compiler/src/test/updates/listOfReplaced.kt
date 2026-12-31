enum class Mode { A, B<<|, C>> }
interface Shape { fun area(): Int<<|; fun name() = "s">> }
class Square(val a: Int) : Shape { override fun area() = a * a }
sealed class Event<<(val id: Int)|(val id: Int, val at: Int = 7)>> { class Click(id: Int) : Event(id); class Key(id: Int, val code: String) : Event(id) }
fun each(l: List<Mode>, f: (Mode) -> Unit) { for (x in l) f(x) }
fun forEach(l: List<Mode>, f: (Mode) -> Unit) = l.forEach { f(it) }
fun handlers(l: List<Mode>, f: (Mode) -> Unit) = l.map { { f(it) } }
fun known(l: List<Mode>, s: Set<Mode>) = l.any { it in s }
fun text(l: List<Mode>) = l.joinToString { "<$it>" }
fun first(m: Map<Mode, List<Shape>>) = m.values.first().first().area()
fun areas(l: List<Shape>) = l.sumOf { it.area() } + l.first().area()
fun ids(l: List<Event>) = l.map { it.id } + l.mapNotNull { (it as? Event.Key)?.code }
class Holder(val all: List<Mode>) { val top = all.last(); fun size() = all.size; private val sorted = all.sortedDescending(); fun low() = sorted.first() }
fun result(): String { var log = ""; val all = Mode.entries; each(all) { log += it }; forEach(all) { log += it }; handlers(all) { log += it }.forEach { it() }
 val h = Holder(all); val shapes = listOf<Shape>(Square(2), Square(3))
 return log + known(all, setOf(Mode.B)) + text(all) + first(mapOf(Mode.A to shapes)) + areas(shapes) + ids(listOf(Event.Click(1), Event.Key(2, "k"))) + h.top + h.low() + h.size() }
