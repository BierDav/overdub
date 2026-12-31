// REFUSED: sample.Size exists only in the update or is replaced by it, so it has no Java class.
enum class Size { S, L<<|, XL>> }
fun result(): String = java.util.EnumMap<Size, Int>(Size::class.java).also { it[Size.L] = Size.entries.size }.toString()
