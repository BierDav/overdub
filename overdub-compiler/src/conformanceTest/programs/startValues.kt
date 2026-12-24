// The JVM leaves out a start value that a new object has anyway, so what the constructor of the
// super class wrote stays there.
open class Base {
    open fun setup() {}

    init {
        setup()
    }
}

class Derived : Base() {
    override fun setup() {
        flag = true
        byte = 1
        number = 2
        text = "set"
        boxed = 3
        negative = 4.0
        unsigned = 5u
    }

    var flag = false
    var byte = 0.toByte()
    var number = 0
    var text: String? = null
    var boxed: Int? = 0
    var negative = -0.0
    var unsigned = 0u
}

fun box(): String {
    val d = Derived()
    val all = "${d.flag} ${d.byte} ${d.number} ${d.text} ${d.boxed} ${d.negative} ${d.unsigned}"
    // -0.0 is not the value of a new field, and a nullable number is an object
    return if (all == "true 1 2 set 0 -0.0 5") "OK" else all
}
