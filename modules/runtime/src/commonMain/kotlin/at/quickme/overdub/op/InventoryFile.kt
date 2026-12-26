package at.quickme.overdub.op

/**
 * Same bytes in the compiler, the CLI and the app. Numeric IDs belong to one installation. Symbols
 * are the stable names of entries and native calls, shortened like manifest hashes.
 */
internal fun inventoryFile(
    family: String,
    lines: List<String>,
    portable: Set<Int>,
    symbol: (String) -> String,
): String = buildString {
    appendLine(family)
    for (line in lines) {
        val p = line.split('\t')
        when (p[0]) {
            "F" -> {
                val id = p[1].toInt()
                if (id >= 0)
                    appendLine("E $id ${symbol(p[3])} ${if (id in portable) p[2] else "-"}")
            }
            "N",
            "n" -> appendLine("N ${p[1]} ${symbol(p[2])}")
        }
    }
}
