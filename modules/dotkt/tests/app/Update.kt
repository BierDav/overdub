package sample

class Tri(val a: Int) : Shape { override fun area() = a * 7; override fun name() = "tri" }

fun c1(): String { val l = mutableListOf(1, 2); l.add(3); put(l, 4); return "" + l.size + "," + sumAll(l) + "," + l[3] }

fun c2(): String { val m = mutableMapOf("a" to 1); m["b"] = 5; return "" + m["b"] + m["a"] }

fun c3(): String { val b = Box(5); val o = b.swap(6); return "" + o + b.value }

fun c4(): String = "" + twice(3) { it * 5 } + "," + applyTo(4) { "v" + it }

fun c5(): String = describe(Tri(3)) + "," + describe(Sq(3))

fun c6(): String { val p = P(1, "a"); return "" + p + (p == P(1, "a")) + p.copy(x = 9).x }

fun c7(): String = try { throw IllegalStateException("boom") } catch (e: IllegalStateException) { "caught " + e.message }

fun c8(): String { val l: List<Any?> = listOf(1, 2); @Suppress("UNCHECKED_CAST") val i = l as List<Int>; return "" + sumAll(i) }

fun arithmetic(x: Int): Int = x * 5 - 3
