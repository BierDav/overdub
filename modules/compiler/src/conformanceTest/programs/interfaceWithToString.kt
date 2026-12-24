interface Plain

interface Named {
    override fun toString(): String
}

interface Both : Plain, Named

class Impl : Both {
    override fun toString() = "OK"
}

fun box(): String = (Impl() as Both).toString()
