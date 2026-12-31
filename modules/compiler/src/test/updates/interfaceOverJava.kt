// The code for the members of the new interfaces is in Java classes.
abstract class Bytes : java.io.ByteArrayOutputStream()
<<|interface Sized { fun size(): Int }
fun sizeOf(s: Sized) = s.size()
class Counted : Bytes(), Sized
interface Emptied { fun clear() }
fun empty(e: Emptied) = e.clear()
open class Numbers : ArrayList<Int>() { fun twice() = size * 2 }
class Low : Numbers(), Emptied>>
class Some : ArrayList<Int>()
fun result(): String =
    <<"a"|Counted().let { it.write(1); it.write(2); "${sizeOf(it)} ${it.size()}" } +
        Low().let { it.add(1); val n = it.twice(); empty(it); "$n$it${Some()}" }>>
