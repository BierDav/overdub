// Kotlin generates `toArray` for a collection, but not if the app has one.
open class Own(val a: List<Int>) : AbstractList<Int>() {
    override val size get() = a.size
    override fun get(index: Int) = a[index]
    public override fun toArray(): Array<Any?> = arrayOf("old")
    open fun toArray(between: String) = a.joinToString(between)
}
fun make(): Own =
    <<Own(listOf(1, 2))|object : Own(listOf(1, 2)) {
        override fun toArray(): Array<Any?> = arrayOf("new")
        override fun toArray(between: String) = "new" + super.toArray(between)
    }>>
fun show(o: Own) = "${o.toArray().toList()} ${o.toArray("-")}"
fun result() = show(make()) + (make() as java.util.Collection<Int>).toArray().toList()
