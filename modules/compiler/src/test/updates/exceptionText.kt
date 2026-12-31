// Java's exceptions have a `toString` that Kotlin does not know. `Err` exists natively and in the update.
open class Own(<<|val more: Int = 1>>) : Exception("m") {
    override fun toString() = "E:" + super.toString().substringAfter(": ") + <<1|2>>
}
open class Err(m: String) : Exception(m)
class Low : Err("e") { override val message get() = super.message + "!" }
fun make(): Exception = <<Exception("a")|object : Exception("b") { override fun toString() = "new" + super.toString().takeLast(3) }>>
fun result() = "${Own()} ${make()} ${Low().message} ${Low().toString().takeLast(3)}"
