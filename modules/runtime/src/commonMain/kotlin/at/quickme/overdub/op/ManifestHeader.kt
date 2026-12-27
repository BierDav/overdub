package at.quickme.overdub.op

/** The first two lines suffice for discovery. Only linking needs the full, verified inventory. */
internal class ManifestHeader(lines: List<String>) {
    val build = lines.firstOrNull()?.removePrefixOrNull("H\t")?.ifEmpty { null }
    private val fields = lines.getOrNull(1)?.removePrefixOrNull("universal\t")?.split(' ')
    val family = fields?.firstOrNull()
    val storage = fields?.getOrNull(1)
    val digest = fields?.getOrNull(2)
    val portable = fields?.getOrNull(3)?.split(',')?.filter { it.isNotEmpty() }.orEmpty()
    val complete = fields?.size == 4

    private fun String.removePrefixOrNull(prefix: String) =
        if (startsWith(prefix)) substring(prefix.length) else null
}
