// An array of an enum or a class of the update in code that only reads it, and next to others.
interface Named { fun label(): String }
enum class Mode : Named { A, B<<|, C>>; override fun label() = "m" + name }
class Other : Named { override fun label() = "o" }
fun names(vararg all: Named) = all.joinToString { it.label() }
fun pick(b: Boolean): String { val all = if (b) Mode.values() else arrayOf(Other()); return all.joinToString { it.label() } }
fun read(): String { val all: Array<out Named> = Mode.values(); var s = all[0].label() + all.size + all.indices.last
 for (x in all) s += x.label(); all.forEach { s += it.label() }; for ((i, x) in all.withIndex()) s += "$i${x.label()}"
 return s + all.map { it.label() } + all.first().label() + all.toList().size + { all.last().label() }() }
fun local(): String { class P(val a: Int); val x = arrayOf(P(1), P(<<2|3>>)); val y = arrayOf(x, x); return "${y[0][1].a}${x.map { it.a }}" }
class Page(val n: Int) : Named, java.io.Serializable { override fun label() = "p" + n }
fun put(x: java.io.Serializable) = "put" + (x as Page).n
fun open(b: Boolean): String { val to = if (b) Mode.A else Page(1); return when (to) { is Page -> put(to); else -> "m" } }
fun text(x: Any) = (x as? Array<String>)?.size ?: 0
class Store { val all = HashMap<String, Any>(); fun save(a: Array<Named>) { all["n"] = a }; fun load() = (all["n"] as Array<Named>).toList() }
fun stored() = Store().run { save(arrayOf(Other())); load().size }
fun refs(): Int { val all: Array<out Named> = Mode.values(); val get = all::get; return get(0).label().length + text(arrayOf("a")) }
fun sizes(): Int { val all: Array<out Named>? = Mode.values(); return all!!.size + all!!.sumOf { it.label().length } }
fun result() = open(true) + open(false) + stored() + refs() + sizes() + names(*Mode.values()) + names(Mode.A) + pick(true) + pick(false) + read() + local()
