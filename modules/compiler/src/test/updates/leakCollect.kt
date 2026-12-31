// FILE: App.kt
import kotlinx.coroutines.flow.*
class Big(val i: Int) { val a = ByteArray(1_000_000) }
val refs = ArrayList<java.lang.ref.WeakReference<Big>>()
val source = MutableSharedFlow<Int>(extraBufferCapacity = 10)
class Screen { fun load(i: Int) = Big(i).also { refs += java.lang.ref.WeakReference(it) }
    suspend fun run() { val first = load(0); check(first.i == 0); source.collect { val b = load(it); try { delay(1); check(b.a.size > <<1|2>>) } finally { delay(1) } } } }
fun alive(): Int { for (i in 0 until 20) { System.gc(); Thread.sleep(10); if (refs.none { it.get() != null }) return 0 }; return refs.count { it.get() != null } }
fun result(): String = runBlocking { val j = launch { Screen().run() }; yield(); val a = alive(); repeat(3) { source.emit(it) }; while (refs.size < 4) delay(5); delay(50); val b = alive(); j.cancel(); "<<old|new>>$a$b${refs.size}" }
