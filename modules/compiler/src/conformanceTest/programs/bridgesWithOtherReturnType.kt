interface Source<out T> {
    fun read(): T
}

interface Text : Source<CharSequence> {
    override fun read(): String
}

abstract class Cached : Text {
    abstract override fun read(): String
}

class Impl : Cached() {
    override fun read() = "OK"
}

fun box(): String = (Impl() as Source<*>).read().toString()
