class Out(size: Int) : java.io.ByteArrayOutputStream(size) {
    fun first() = <<buf[0].toInt()|buf[0].toInt() + count>>
    fun back() { <<count--|count -= 2>> }
}
class Dot(x: Int) : java.awt.Point(x, 2) { fun sum() = <<x + y|x - y>>; fun move() { <<x += 5; y = 1|y = 7>> } }
fun result(): String { val o = Out(4); o.write(65); o.write(66); val f = o.first(); o.back(); val d = Dot(1); d.move(); return "$f $o ${o.size()} ${d.sum()}" }
