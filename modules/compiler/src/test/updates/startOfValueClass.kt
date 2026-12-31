val log = mutableListOf<Any>()
@JvmInline value class Id(val x: Int) { init { log.add(x); log.add(this<<|.x + 1>>) } }
@JvmInline value class Twice(val x: Int) { init { log.add(x) }
    init { log.add(x + 2<<|0>>) } }
@JvmInline value class Both(val x: Int) {
    constructor(d: Double) : this(-d.toInt()) { log.add(d); log.add(x) }
    init { log.add(x * 2<<|0>>) }
}
class Plain(val x: Int) {
    constructor(d: Double) : this(-d.toInt()) {
        class Inner(val x: Int) { constructor(x: Long) : this(x.toInt()) { log.add(x) } }
        Inner(5L); log.add(d)
    }
    val y = x + 1
    init { log.add(x); log.add(y<<| + 1>>) }
}
fun result(): String {
    log.clear(); Id(3); Twice(4); Both(5); Both(-6.0); Plain(7); Plain(-8.0)
    return log.map { if (it is Id) "id" else it }.toString()
}
