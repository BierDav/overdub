class Out(size: Int) : java.io.ByteArrayOutputStream(size) {
    var n = <<0|10>>
    fun first() = buf[0].toInt() + count
    fun back() { count-- }
    fun swap(to: ByteArray) { buf = to; count = to.size }
}
class Dot(x: Int) : java.awt.Point(x, <<2|3>>) { fun sum() = x + y; fun move() { x += 5; this.y = 7 } }
open class Base(size: Int) : java.io.ByteArrayOutputStream(size) { fun used() = count }
class Below : Base(8) { val m = <<1|2>>; fun both() = used() + count + buf.size }
fun result(): String {
    val o = Out(4); o.write(65); o.write(66)
    var s = "$o ${o.n} ${o.first()} "
    o.back(); s += "$o ${o.size()} "
    o.swap(byteArrayOf(67, 68, 69)); s += o
    val d = Dot(1); s += " ${d.sum()} ${d.x}"; d.move(); s += " ${d.sum()} ${d.x} ${d.y} ${d.getX()}"
    val b = Below(); b.write(1); return s + " ${b.both()} ${b.m}"
}
