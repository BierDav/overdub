enum class Mode { A, B }
open class Modes : ArrayList<Mode>() { open fun mark() = "m" }
fun make(): Modes = <<Modes()|object : Modes() { override fun mark() = "new" }>>
fun result() = make().run { add(Mode.B); mark() + this + (this as java.util.Collection<Mode>).toArray().size + size }
