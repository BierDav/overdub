interface Named { val name: String; val ordinal: Int }
interface Same { override fun equals(other: Any?): Boolean; override fun hashCode(): Int; override fun toString(): String }
enum class Mode : Named, Same { A, B<<|, C>> }
enum class Plain { A, B<<|, C>>; override fun toString() = "m" + super.toString() }
data class Setting(val mode: Mode, val plain: Plain?)
fun named(n: Named) = n.name + n.ordinal
fun same(a: Same, b: Same) = "$a" + (a == b) + (a.hashCode() == b.hashCode())
fun result() = "${Mode.entries.map { named(it) + same(it, it) }} ${same(Mode.A, Mode.B)} ${setOf(Setting(Mode.B, Plain.B), Setting(Mode.B, Plain.B)).size} ${Setting(Mode.A, null)} ${Plain.entries}"
