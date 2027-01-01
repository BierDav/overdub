// Arrays of an enum that the update replaces, in generic classes and functions of Kotlin.
interface Labeled { val label: String }
enum class Mode(override val label: String) : Labeled { A("a"), B("b")<<|, C("c")>> }
fun labels(x: Any?) = (x as Array<Labeled>).size
class Repo<T>(first: T) {
    private val all = mutableListOf<T>()
    var last: T? = null
    init { all.add(first) }
    fun add(v: T) { all += v; println("$v ${v.hashCode()} ${v == all.first()}"); last = v ?: last }
    fun get(i: Int): T = all[i]
    fun find(f: (T) -> Boolean): T? = all.firstOrNull(f)
}
data class Ui<T>(val items: T, val n: Int = 0)
sealed class Res<out T> { class Ok<T>(val v: T) : Res<T>(); object No : Res<Nothing>() }
class Later<T>(val f: () -> T)
fun classes(): String {
    val r = Repo(Mode.values())
    r.add(Mode.values())
    return "" + r.get(1).size + r.last!!.size + r.find { it.size > 1 }!!.size + Ui(Mode.values()).copy(n = 2).items.size +
        Res.Ok(Mode.values()).v.size + Later { Mode.values() }.f().size
}
fun ofKotlin(): String {
    val a = Mode.values()
    val l = listOf(a)
    println(a)
    return "" + l.first().size + l.contains(a) + (l.toString() == "") + (a.equals(1)) + a.contentToString() + a.let { it.size } +
        a.also { }.size + with(a) { size } + requireNotNull(a).size + mapOf("a" to a)["a"]!!.size + (a to 1).first.size +
        a.associateBy { it.label }.keys + a.groupBy { it.label.length }.values
}
fun result() = classes() + ofKotlin() + labels(arrayOf<Labeled>(Mode.A))
