open class Base { open fun id() = "base" }
interface Counts : Map<String, Int> { fun sum() = values.sum() }
interface Scores<K> : MutableMap<K, Int> { fun sum() = values.sum() }
interface Named : Scores<String>
class A : Counts, Map<String, Int> by mapOf("a" to 1)
class B : Named, MutableMap<String, Int> by mutableMapOf("a" to 1)
class C : Base(), Counts, Map<String, Int> by mapOf("c" to 3)
<<|class NewA : Counts, Map<String, Int> by mapOf("b" to 2)>>
<<|class NewB : Named, MutableMap<String, Int> by mutableMapOf("b" to 2)>>
<<|class NewC : Base(), Counts, Map<String, Int> by mapOf("b" to 2)>>
fun old(m: Map<String, Int>) = "" + m.getOrDefault("a", 5) + m.size + m.keys
fun change(m: MutableMap<String, Int>) = "" + m.getOrDefault("a", 5) + m.remove("b", 2) + m.replace("a", 4) + m.putIfAbsent("c", 3) + m.getOrPut("d") { 6 } + m.toSortedMap()
fun result() = old(A()) + change(B()) + old(C())<<| + old(NewA()) + change(NewB()) + old(NewC())>>
