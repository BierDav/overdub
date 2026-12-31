// Each constructor of the class above has a class of its own in the store build.
open class First(<<|val more: Int = 1>>) : Exception("a") {
    override fun toString() = "1" + super.toString().takeLast(3) + <<1|2>>
}
open class Second(<<|val more: Int = 1>>) : Exception("b", null) {
    override fun toString() = "2" + super.toString().takeLast(3) + <<1|2>>
}
open class Seeded(<<|val more: Int = 1>>) : java.util.Random(5) {
    override fun next(bits: Int) = super.next(bits) % 10 + <<1|20>>
}
open class Free(<<|val more: Int = 1>>) : java.util.Random() {
    override fun next(bits: Int) = (super.next(bits) and 0) + <<1|2>>
}
open class Own(val n: String) { constructor(n: Int) : this("n$n"); open fun name() = n }
open class ByText(<<|val more: Int = 1>>) : Own("t") { override fun name() = super.name() + <<1|2>> }
open class ByNumber(<<|val more: Int = 1>>) : Own(7) { override fun name() = super.name() + <<1|2>> }
fun result() =
    "${First()} ${Second()} ${Seeded().nextInt()} ${Free().nextInt()} ${ByText().name()} ${ByNumber().name()}"
