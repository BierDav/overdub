// Between these classes and the Java map is a Kotlin class with a `size` of its own.
open class Doubled(<<|val more: Int = 1>>) : AbstractMutableMap<String, Int>() {
    val n = <<1|2>>
    val all = LinkedHashMap<String, Int>()
    override val entries get() = all.entries
    override fun put(key: String, value: Int) = all.put(key, value * n)
    override fun get(key: String) = all[key]?.plus(n)
}
class Some : AbstractMutableMap<String, Int>() {
    val all = LinkedHashMap<String, Int>()
    override val entries get() = all.entries
    override fun put(key: String, value: Int) = all.put(key, value)
}
open class Sized(<<|val more: Int = 1>>) : AbstractMutableMap<String, Int>() {
    val all = LinkedHashMap<String, Int>()
    override val size: Int get() = all.size + <<1|2>>
    override val keys: MutableSet<String> get() = all.keys
    override val entries get() = all.entries
    override fun put(key: String, value: Int) = all.put(key, value)
}
fun make(): MutableMap<String, Int> =
    <<HashMap<String, Int>()|object : AbstractMutableMap<String, Int>() {
        val all = LinkedHashMap<String, Int>()
        override val entries get() = all.entries
        override fun put(key: String, value: Int) = all.put(key, value * 2)
    }>>
fun result(): String {
    val m = Doubled()
    m["a"] = 1
    m["b"] = 2
    val other = make()
    other["a"] = 1
    return "${m.size} ${m.keys} ${m.values} ${m["a"]} ${other.entries} ${other.size} ${other.keys} ${Some().size} ${Sized().let { it["c"] = 1; "${it.size} ${it.keys} ${it.values}" }}"
}
