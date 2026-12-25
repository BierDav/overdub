package sample

interface Shape { fun area(): Int; fun name(): String = "shape" }

class Sq(val s: Int) : Shape { override fun area() = s * s }

class Box<T>(var value: T) { fun swap(v: T): T { val o = value; value = v; return o } }

data class P(val x: Int, val y: String)

fun <T, R> applyTo(v: T, f: (T) -> R): R = f(v)

fun twice(v: Int, f: (Int) -> Int): Int = f(f(v))

fun sumAll(l: List<Int>): Int { var n = 0; for (i in l) n += i; return n }

fun put(l: MutableList<Int>, v: Int) { l.add(v) }

fun describe(s: Shape): String = s.name() + s.area()

fun use(): String { val b = Box(1); b.swap(2); val m = mutableMapOf("a" to 1); m["b"] = 2; val l = mutableListOf(1); l.add(2); put(l, 3); return "" + b.value + m["b"] + l.size + l[0] + P(1, "a") + applyTo(3) { it + 1 } + twice(1) { it * 2 } + describe(Sq(2)) + sumAll(l) }

fun result(): String = listOf(
    c1(), c2(), c3(), c4(), c5(), c6(), c7(), c8(), use(),
    arithmetic(7).toString(), arithmetic(Int.MAX_VALUE).toString(),
).joinToString("|")
