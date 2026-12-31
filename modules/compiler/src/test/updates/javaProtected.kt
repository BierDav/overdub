// Java shares its protected members with the package. An update can override them like all others.
open class Lru : LinkedHashMap<String, Int>() {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 1
}
fun lru(): MutableMap<String, Int> =
    <<Lru()|object : LinkedHashMap<String, Int>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?) = size > 2
    }>>
open class Local : ThreadLocal<Int>() { override fun initialValue() = 1 }
fun local(): ThreadLocal<Int> = <<Local()|object : ThreadLocal<Int>() { override fun initialValue() = 2 }>>
open class Fixed(<<|val more: Int = 1>>) : java.util.Random(5) {
    val n = <<1|2>>
    override fun next(bits: Int) = n
}
fun result(): String {
    val l = lru()
    for (i in 1..5) l["k$i"] = i
    return "$l ${local().get()} ${Fixed().nextInt()} ${Fixed().nextInt(10)}"
}
