package at.quickme.overdub.server

import at.quickme.overdub.console.Plan

/**
 * What an app says about itself, see `Reports` in the runtime. Anybody can send one, so nothing in
 * it is trusted: numbers are only compared, and texts are cut off.
 */
class Report(
    val device: String,
    val platform: String,
    val running: Long?,
    val worked: Boolean,
    val failed: Long?,
    val crash: Crashed?,
    val groups: Set<String>,
    val signals: List<Counted>,
) {
    class Crashed(val update: Long, val trace: String)

    /** @property update that ran when it was counted, null for the shipped app */
    class Counted(val update: Long?, val amount: Int, val name: String)

    companion object {
        /** What `latest` says, so that the app sends one. */
        const val ASK = "check-in 1"

        const val MAX_SIZE = 32 * 1024
        private const val MAX_SIGNAL = 10_000
        /** An app has at most 50. */
        private const val MAX_SIGNALS = 100
        private val ID = Regex("[0-9a-f]{32}")
        private val PLATFORMS = setOf("android", "ios", "macos", "desktop")

        /** Null if it is none. What it does not know, it ignores: later apps may say more. */
        fun parse(text: String): Report? {
            val lines = text.lines()
            if (lines.first() != ASK) return null
            // the crash is the last thing and has many lines
            val end =
                lines.indexOfFirst { it.startsWith("crash ") }.takeIf { it >= 0 } ?: lines.size
            fun all(key: String) =
                lines.take(end).filter { it.startsWith("$key ") }.map { it.substringAfter(' ') }
            val running = all("running").firstOrNull()?.split(' ')
            return Report(
                device = all("id").firstOrNull()?.takeIf(ID::matches) ?: return null,
                platform = all("platform").firstOrNull()?.takeIf { it in PLATFORMS } ?: "other",
                running = running?.first()?.toLongOrNull(),
                worked = running?.getOrNull(1) == "worked",
                failed = all("failed").firstOrNull()?.toLongOrNull(),
                crash =
                    lines.getOrNull(end)?.substringAfter(' ')?.toLongOrNull()?.let {
                        Crashed(it, lines.drop(end + 1).joinToString("\n").trimEnd())
                    },
                groups = all("group").filterTo(HashSet(), Plan.WORD::matches),
                signals =
                    all("signal").take(MAX_SIGNALS).mapNotNull { line ->
                        val (update, amount, name) =
                            line.split(' ').takeIf { it.size == 3 } ?: return@mapNotNull null
                        val count = amount.toIntOrNull()?.coerceIn(0, MAX_SIGNAL)
                        if (count == null || !Plan.WORD.matches(name)) null
                        else Counted(update.toLongOrNull(), count, name)
                    },
            )
        }
    }
}
