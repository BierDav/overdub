enum class Mode { A, B<<|, C>> }
inline fun List<Mode>.firstText() = first().toString()
inline fun each(l: List<Mode>, f: () -> Unit) { for (x in l) { x.hashCode(); f() } }
inline fun twice(l: List<Mode>) = l.firstText() + l.firstText()
fun title(l: List<Mode>, s: String = l.first().toString()) = s + l.size
open class Page { open fun name(l: List<Mode>, s: String = l.last().toString()) = s }
class Home : Page() { override fun name(l: List<Mode>, s: String) = "home $s" }
class Bar(l: List<Mode>, val s: String = l.first().toString())
fun show(l: List<Mode>) = l.firstText()
fun showTwice(l: List<Mode>) = twice(l)
fun count(l: List<Mode>): Int { var n = 0; each(l) { n++ }; return n }
fun showTitle(l: List<Mode>) = title(l)
fun showName(l: List<Mode>) = Home().name(l)
fun showBar(l: List<Mode>) = Bar(l).s
fun result() = Mode.entries.let { show(it) + showTwice(it) + count(it) + showTitle(it) + showName(it) + showBar(it) }
