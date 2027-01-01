package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.Toolchain
import at.quickme.overdub.compiler.parts.Manifest
import java.io.File

/**
 * The manifest of a release that another version of this plugin has built, for a comparison with
 * what this one makes. Null if there can be no update, which it reports.
 */
internal fun OverdubExtension.asIfBuiltHere(released: Manifest): Manifest? {
    val app = Toolchain(released)
    val now = Toolchain(toolchain)
    fun refuse(why: String): Manifest? {
        refuse(
            released,
            listOf(
                "the installed app was built with another toolchain. App: $app, now: $now. $why"
            ),
        )
        return null
    }
    // The format also says what the numbers and entry points in the installed app mean.
    if (!app.canChangeTo(now) || o["mode"] != "patch")
        return refuse(
            "Use the Kotlin and Overdub versions from the store build or ship a new store build"
        )
    val folder =
        o["described"]?.let(::File)
            ?: return refuse(
                "Run `overdub update`, which also asks the plugin of the store build what has changed"
            )
    val (before, after) =
        listOf(BY_RELEASE, BY_THIS).map { name ->
            File(folder, name).takeIf { it.isFile }?.let { Manifest(it.readLines()) }
                ?: return refuse("$name is missing in $folder. Run `overdub update` again")
        }
    if (!Toolchain(before).isSame(app) || !Toolchain(after).isSame(now))
        return refuse(
            "The descriptions in $folder are from other versions. Run `overdub update` again"
        )
    val both = OtherPlugin(released.lines, before.lines, after.lines)
    if (both.problems.isNotEmpty())
        return refuse(
            "The two plugins describe this source differently: ${both.problems.take(FEW).joinToString()}. " +
                "Use the Overdub version from the store build or ship a new store build"
        )
    return Manifest(both.lines())
}

internal const val BY_RELEASE = "release.manifest"
internal const val BY_THIS = "this.manifest"
private const val FEW = 3

/**
 * Rewrites the manifest of a release that another version of this plugin has built, as if this one
 * had built it.
 *
 * Hashes come from generated code, so those of two versions cannot be compared. But the plugin of
 * the release can describe the new source, too. Where its hash is still the one in the release,
 * nothing has changed, and the hash that this plugin finds for the same source means the same.
 * Everywhere else there is a hash that fits nothing. See ADR 0024.
 *
 * @param release what the plugin of the release wrote then
 * @param before what it writes about the new source
 * @param now what this plugin writes about the new source
 */
internal class OtherPlugin(
    private val release: List<String>,
    before: List<String>,
    now: List<String>,
) {
    private val before = facts(before)
    private val now = facts(now)

    /** Why the two plugins cannot be compared. Then no update is possible. */
    val problems: List<String> = buildList {
        // One that is gone from the source would otherwise be left out without a word.
        val known = KINDS.keys + ABOUT_APP + WHOLE + FOR_JAVA + now.map(::kindOf)
        for (kind in release.map(::kindOf).distinct() - known) add(
            "this version does not know what '$kind' in the release is"
        )
        for (lines in listOf(before, now)) lines
            .mapNotNull(::factOf)
            .groupBy { it.name }
            .filterValues { it.size > 1 }
            .keys
            .forEach { add("'$it' is there twice") }
        val all = this@OtherPlugin.before.keys + this@OtherPlugin.now.keys
        for (name in all) {
            val a = this@OtherPlugin.before[name]
            val b = this@OtherPlugin.now[name]
            if (a == null || b == null) add("only one of them knows '$name'")
            else if (a.fixed != b.fixed) add("they do not agree about '$name'")
        }
    }

    /** The manifest of the release with the hashes of this plugin. */
    fun lines(): List<String> = release.map { line ->
        val old = factOf(line)
        val a = old?.let { before[it.name] }
        val b = old?.let { now[it.name] }
        // Without a and b it is gone from the source, or no fact about it.
        if (old == null || a == null || b == null || a.hashes == b.hashes) line
        else
            old.with(
                old.hashes.mapIndexed { i, hash ->
                    if (hash == a.hashes[i]) b.hashes[i] else "$CHANGED$hash"
                }
            )
    }

    /**
     * One line about the source.
     *
     * @param name what it is about
     * @param columns the whole line
     * @param places the columns that are only good to be compared with another one
     */
    private class Fact(
        val name: String,
        private val columns: List<String>,
        private val places: List<Int>,
        ignored: Int?,
    ) {
        val hashes = places.map { columns[it] }
        val fixed = columns.filterIndexed { i, _ -> i !in places && i != ignored }

        fun with(hashes: List<String>): String =
            columns
                .mapIndexed { i, old -> places.indexOf(i).let { if (it < 0) old else hashes[it] } }
                .joinToString("\t")
    }

    private companion object {
        /** No hash starts like this. */
        const val CHANGED = "changed "

        /** The columns with a hash and the first column of the name, by the kind of line. */
        val KINDS =
            mapOf(
                "F" to (listOf(2) to 3),
                "k" to (listOf(1) to 2),
                "b" to (listOf(1) to 2),
                "C" to (listOf(1) to 2),
                "G" to (listOf(1) to 2),
                "K" to (listOf(1) to 2),
                "R" to (listOf(1, 3) to 2),
                "U" to (listOf(1) to 2),
                // what other modules and Java copy: the second column is the code itself
                "D" to (listOf(2) to 7),
                "A" to (listOf(2) to 7),
                // These have no hash, so both plugins have to say the same. So do they for all
                // kinds that are not here.
                "P" to (emptyList<Int>() to 2),
                "J" to (emptyList<Int>() to 2),
                "O" to (emptyList<Int>() to 1),
                "L" to (emptyList<Int>() to 5),
            )

        /** Without a hash and a name: the whole line has to be the same. */
        val WHOLE = setOf("E", "M", "a")

        /** What the Java code of the module can use, see `Exports`. */
        val FOR_JAVA = listOf("@", "D", "A", "L", "a").map { "j $it" }

        /**
         * Lines about the app and not about its source: they count as the release has them. Numbers
         * of entry points differ in every build, and names without one are refused later. Beta.10
         * did not write a `g`. All later versions have to write the same there.
         */
        val ABOUT_APP =
            setOf(
                "g",
                "universal",
                "H",
                "V",
                "@",
                "m",
                "Z",
                "c",
                "N",
                "n",
                "B",
                "s",
                "d",
                "S",
                "T",
                "I",
                "X",
                "Y",
            )

        /** The line for Java has another kind of line behind it. */
        fun kindOf(line: String): String {
            val columns = line.split('\t')
            return if (columns[0] == "j") "j ${columns.getOrNull(1)}" else columns[0]
        }

        fun facts(lines: List<String>) = lines.mapNotNull(::factOf).associateBy { it.name }

        fun factOf(line: String): Fact? {
            val columns = line.split('\t')
            val kind = columns[0]
            if (kind in ABOUT_APP) return null
            // for the Java code of the module, with the lines of the others behind it
            val shift = if (kind == "j") 1 else 0
            val (hashes, name) =
                KINDS[columns[shift]] ?: return Fact(line, columns, emptyList(), null)
            val number = 1.takeIf { kind == "F" }
            return Fact(
                columns.take(shift + 1).joinToString(" ") + " " + columns[name + shift],
                columns,
                hashes.map { it + shift },
                number,
            )
        }
    }
}
