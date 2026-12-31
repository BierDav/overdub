// An interface of the app that is a collection of something: Java needs each of its methods once.
interface Tags : Iterable<String> { fun mark(): String }
open class Few(<<|val more: Int = 1>>) : Tags {
    val n = <<1|2>>
    override fun iterator() = listOf("x", "y").iterator()
    override fun mark() = "m$n"
}
interface Names : List<String> { fun mark(): String }
open class Many(<<|val more: Int = 1>>) : Names {
    val n = <<1|2>>
    val all = listOf("x", "y")
    override val size get() = 2
    override fun isEmpty() = false
    override fun contains(element: String) = element in all
    override fun containsAll(elements: Collection<String>) = false
    override fun get(index: Int) = all[index]
    override fun indexOf(element: String) = all.indexOf(element)
    override fun lastIndexOf(element: String) = 0
    override fun iterator() = all.iterator()
    override fun listIterator() = all.listIterator()
    override fun listIterator(index: Int) = all.listIterator(index)
    override fun subList(fromIndex: Int, toIndex: Int) = all
    override fun mark() = "n$n"
}
open class Table(<<|val more: Int = 1>>) : java.util.Hashtable<String, Int>() { val n = <<1|2>> }
fun result(): String {
    val f = Few()
    val m = Many()
    val t = Table()
    t["a"] = 1
    return "${f.map { it }} ${f.mark()} ${m.size} ${m.map { it }} ${m.mark()} ${ArrayList(m)} $t ${t.size} ${t.n} ${t.keys}"
}
