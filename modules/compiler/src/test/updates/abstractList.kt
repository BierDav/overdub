open class Own : AbstractMutableList<Int>() {
    val all = ArrayList<Int>()
    override val size get() = all.size
    override fun get(index: Int) = all[index] <<+ 0|+ 1>>
    override fun add(index: Int, element: Int) { all.add(index, element) }
    override fun removeAt(index: Int) = all.removeAt(index)
    override fun set(index: Int, element: Int) = all.set(index, element)
}
fun result(): String { val o = Own(); o.add(3); o.add(4); return "$o ${o.toList()}" }
