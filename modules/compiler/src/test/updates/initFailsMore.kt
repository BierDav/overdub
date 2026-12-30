val log = ArrayList<String>(); enum class Any1 { P }; fun oom() = OutOfMemoryError("fake")
<<|enum class E(val v: Int) { A(1), B("x".toInt()) }
object Outer { init { log.add("outer") }; val i = Inner.v }
object Inner { init { log.add("inner") }; val v: Int = throw oom() }
class K { companion object { val c = run { log.add("K"); check(log.size > 100); 1 }; fun f() = 2 } }>>
fun t(b: () -> Any?): String = try { "" + b() } catch (e: Error) { log.add(e.toString()); "E" } catch (e: Exception) { "X" + e }
fun work(): String = <<"old"|t { E.A } + t { E.B.v } + t { Outer.i } + t { Inner.v } + t { Outer.i } + t { K.f() } + t { K.c }>>
fun result(): String = work() + log
