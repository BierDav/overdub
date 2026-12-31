// `getSize()` and `size()` are two methods, except in a collection.
interface Grid { val size: Int; fun size(): Int; val values: Int; fun values(): String }
open class Small(<<|val more: Int = 1>>) : Grid {
    override val size = 1
    override fun size() = <<2|3>>
    override val values = 4
    override fun values() = <<"a"|"b">>
}
interface Sized { val size: Int }
open class Bytes(<<|val more: Int = 1>>) : java.io.ByteArrayOutputStream(), Sized {
    override val size = 5
    override fun size() = super.size() + <<1|2>>
}
fun show(g: Grid) = "${g.size} ${g.size()} ${g.values} ${g.values()}"
fun show(s: Sized) = "${s.size}"
fun result() = show(Small()) + show(Bytes()) + Bytes().size()
