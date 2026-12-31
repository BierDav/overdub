<<|class Box<T>(@Volatile var item: T, @Volatile var n: Long, @Volatile var flag: Boolean) { @Volatile var d = 1.5; @Volatile lateinit var late: String; @Volatile private var count = 0; fun hit(): Int { count++; count += 2; return count }; fun has() = this::late.isInitialized }
open class Up { @Volatile var a = 1; init { look() }; open fun look() {} }
class Down : Up() { @Volatile var b: String? = "b"; var seen = ""; override fun look() { seen = "" + b + a }; val seen2 = "" + b + a }
@Volatile var top = 5
@Volatile var never: String? = null
object Obj { @Volatile var o = listOf(1); @Volatile var c: Char = 'x' }>>
class Old(val i: Int) { <<|@Volatile var more: Int = i * 2; @Volatile var txt: String = "t$i">>; fun s() = "" + i <<|+ more++ + more + txt>> }
fun work(): String = <<"old"|run { val b = Box("i", 1L shl 40, true); b.item += "j"; b.n--; b.flag = !b.flag; b.d *= 2; val h = b.has(); b.late = "l"; top += 3; never = never + "n"; Obj.o += 2; Obj.c++; "" + b.item + b.n + b.flag + b.d + b.hit() + b.hit() + h + b.has() + b.late + Down().let { it.a++; it.seen + it.seen2 + it.a + it.b } + top + never + Obj.o + Obj.c }>>
fun bg(b: () -> Unit) = kotlin.concurrent.thread { b() }; fun up(t: Thread) = t.isAlive; fun end(t: Thread) = t.join()
fun spin(): String { <<|val b = Box(0, 0L, false); var bad = 0; val t = bg { for (i in 1..20000) { b.item = i; b.n = i.toLong() } }; while (up(t)) { val n = b.n; if (b.item < n) bad++ }; end(t); return "" + bad + b.n>>
 <<return "s"|>> }
fun result(): String = work() + Old(3).s() + spin()
