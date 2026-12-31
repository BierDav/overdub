open class Own : AbstractMutableSet<String>() {
    val all = ArrayList<String>()
    override val size get() = all.size
    override fun iterator() = all.iterator()
    override fun add(element: String): Boolean { if (element in all) return false; all.add(element + <<"0"|"1">>); return true }
}
class Bag : AbstractMap<String, Int>() { override val entries get() = <<setOf(java.util.AbstractMap.SimpleEntry("a", 1))|setOf(java.util.AbstractMap.SimpleEntry("b", 2))>> }
class Pair2 : AbstractList<Int>() { override val size = 2; override fun get(index: Int) = index * <<2|3>> }
fun result(): String { val o = Own(); o.add("3"); o.addAll(listOf("4", "5")); o.remove("30"); return "$o ${o.toList()} ${Bag()} ${Bag()["b"]} ${Pair2()} ${Pair2().contains(3)}" }
