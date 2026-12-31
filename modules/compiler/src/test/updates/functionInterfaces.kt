import java.util.concurrent.Callable
import kotlinx.coroutines.*
fun interface Shows { fun show(x: Int): String }
fun interface Loads { suspend fun load(x: Int): String }
fun compare(a: Int, b: Int) = a - b
fun text(x: Int) = "t$x"
suspend fun loaded(x: Int) = "s$x".also { yield() }
class Times(val n: Int) : (Int, Int) -> Int { override fun invoke(a: Int, b: Int) = (a - b) * n; fun of(x: Int) = "${x * n}"; fun get() = "$n" }
val sorted = Comparator(::compare)
val sortedByClass = Comparator(Times(1))
fun show(s: Shows) = s.show(4)
fun <T> call(c: Callable<T>): T = c.call()
suspend fun load(l: Loads) = l.load(1)
fun result(): String { val l = listOf(2, 1, 3); val old = "" + l.sortedWith(sorted) + l.sortedWith(sortedByClass) + show(::text) + call(Times(2)::get) + runBlocking { load(::loaded) }
  return old + <<""|l.sortedWith(Comparator { a, b -> b - a }) + l.sortedWith(Comparator(Times(-1)::invoke)) + l.sortedWith(Comparator(Times(-1))) + show { "l$it" } + show(Times(3)::of) + call { "c" } + runBlocking { load { "l$it".also { yield() } } + load(::text) }>> }
