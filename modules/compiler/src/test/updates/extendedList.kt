enum class Mode { A, B }
open class Modes : ArrayList<Mode>() { fun first2() = <<firstOrNull()|lastOrNull()>> }
open class Named(val n: String) : HashMap<String, Int>() { fun show() = <<"$n$size"|"$size$n$this">> }
open class Unique : LinkedHashSet<String>() { override fun add(element: String) = super.add(<<element|element + "!">>) }
fun result(): String {
    val m = Modes().apply { add(Mode.A); add(Mode.B) }
    val n = Named("n").apply { put("a", 1) }
    val u = Unique().apply { add("x"); add("x"); addAll(listOf("y")) }
    return "${m.first2()} ${(m as java.util.Collection<Mode>).toArray().size} ${n.show()} $u ${(u as java.util.Collection<String>).toArray(arrayOf<String>()).size}"
}
