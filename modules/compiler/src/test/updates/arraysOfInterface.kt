// The JVM wants a `Shape[]`, also where the type does not say that there is an array. The update has
// no class `Line` for the JVM, so `arrayOf(Line(1))` has to be a `Shape[]`.
interface Shape { fun area(): Int }
data class Square(val a: Int) : Shape { override fun area() = a * a }
interface Labeled { val label: String }
enum class Mode(override val label: String) : Labeled { A("a"), B("b") { override fun toString() = "bb" }<<|, C("c")>> }
abstract class View(val n: Int) { abstract fun draw(): String }
class Text : View(1) { override fun draw() = "t" }
<<|open class Line(val a: Int) : Shape { override fun area() = a * 3 }
class Dot : Line(5)
interface Round : Shape
class Ball : Round { override fun area() = 7 }
class Image(k: Int) : View(k) { val own = arrayOf(this); override fun draw() = "i$n" }
fun new(a: Int) = Line(a)>>
<<fun new(a: Int) = Square(a)|>>

fun sum(all: Array<out Shape>) = all.sumOf { it.area() }
fun open(x: Any?): Int = (x as Array<Shape?>).sumOf { it?.area() ?: 100 }
fun labels(x: Any?) = (x as Array<out Labeled>).joinToString { it.label }
fun draw(x: Any?) = (x as Array<View>).joinToString { it.draw() }

// what an app keeps without its type
class Saved { private val m = HashMap<String, Any?>(); operator fun <T> set(k: String, v: T) { m[k] = v }; operator fun <T> get(k: String): T? = m[k] as T? }
class Args(vararg p: Pair<String, *>) { val m = p.toMap(); fun shapes() = m["s"] as Array<Shape> }
data class Event<T>(val name: String, val data: T) { fun parts() = listOf(name, data); val map get() = mapOf("name" to name, "data" to data) }
sealed interface State<out T> { data class Ready<T>(val data: T) : State<T>; val any: Any? get() = (this as? Ready<*>)?.data }
abstract class Screen<T> { abstract fun load(): T; fun size() = open(load()) }
interface Has<T> { val x: T }
fun peek(x: Any?) = open((x as Has<*>).x)
interface Handler<T> { fun handle(x: T): Int }
object Shapes : Handler<Array<Shape>> { override fun handle(x: Array<Shape>) = sum(x) }
val handlers = hashMapOf<String, Handler<*>>("s" to Shapes)
fun <T> handle(k: String, x: T) = (handlers[k] as Handler<T>).handle(x)
fun <T> Map<String, Any?>.all(k: String): Array<T> = this[k] as Array<T>
fun rows(x: Any?) = (x as Array<Array<*>>).sumOf { it.size }
val made = arrayOf<Array<*>>(arrayOf("x"))
fun old() = rows(made) + open(Saved().also { it["a"] = arrayOf(Square(1)) }.get<Any>("a"))

fun hidden(): List<Int?> = listOf(
    Saved().also { it["a"] = arrayOf(new(2)) }.get<Array<Shape>>("a")?.let(::sum),
    sum(Args("s" to arrayOf(new(2)), "n" to 1).shapes()),
    open(Event("s", arrayOf(new(2))).parts()[1]),
    open(Event("s", arrayOf(new(3))).map["data"]),
    open(State.Ready(arrayOf(new(2))).any),
    object : Screen<Array<out Shape>>() { override fun load() = arrayOf(new(4)) }.size(),
    peek(object : Has<Array<out Shape>> { override val x = arrayOf(new(5)) }),
    handle("s", arrayOf(new(2))),
    sum(mapOf("s" to arrayOf(new(6))).all<Shape>("s")),
    open(listOf(arrayOf(new(2))).toCollection(ArrayList<Any>())[0]),
    rows(arrayOf(arrayOf(new(1)), Mode.values())),
)
fun copies() = listOf(
    arrayOf(new(1), new(9)).copyOf(3), arrayOf(new(1)) + new(5), Array(3) { new(it) }, arrayOf(new(1), null),
    arrayOf(new(4), new(5)).sliceArray(1..1), arrayOf(*arrayOf(new(1)), new(2)), arrayOf(new(1)).clone(),
).map(::open)
fun local(): Int { class Here(val k: Int) : Shape { override fun area() = k }; return open(arrayOf(Here(<<3|4>>))) + open(arrayOf(object : Shape { override fun area() = 9 })) }
fun result() = "${sum(arrayOf(new(2)))} ${old()} ${hidden()} ${copies()} ${local()} ${labels(Mode.values())} ${labels(arrayOf(Mode.B))} " +
    Mode.values().also { it[0] = Mode.B }[0] + draw(arrayOf(Text()))<<|+ open(arrayOf(Dot())) + open(arrayOf(Line(1), Dot())) + open(arrayOf<Round>(Ball())) +
    draw(arrayOf(Image(2), Image(3))) + draw(Image(4).own)>>
