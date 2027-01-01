// The base class is in the update as well, so its `T : Enum<T>` can be an enum of the update.
enum class Mode { A, B }
<<|enum class Sort { NAME, DATE }
abstract class Options<T : Enum<T> >(val all: List<T>, val f: (T) -> String) { abstract fun title(t: T): String; fun show() = all.joinToString { title(it) + f(it) } }
class SortOptions : Options<Sort>(Sort.entries, { it.name }) { override fun title(t: Sort) = if (t == Sort.NAME) "by name" else "by date" }>>
fun result() = "" + Mode.values().size<<| + SortOptions().show()>>
