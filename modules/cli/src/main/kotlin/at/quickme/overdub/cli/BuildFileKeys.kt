package at.quickme.overdub.cli

import java.io.File

/**
 * The `publicKeys` in the build files of a [project]: what the next store release will trust. They
 * are read without Gradle, so this has to know when it cannot read them.
 */
internal class BuildFileKeys(private val project: File) {
    class Found(val path: String, val lists: List<List<String>>)

    private val texts by lazy {
        project
            .walkTopDown()
            .onEnter { it == project || !it.name.startsWith(".") && it.name !in SKIPPED }
            .maxDepth(4)
            .filter { it.name == "build.gradle.kts" || it.name == "build.gradle" }
            .map {
                it.relativeTo(project).invariantSeparatorsPath to withoutComments(it.readText())
            }
            .toList()
    }

    /** All keys after the first `publicKeys`, also if they are no plain list. */
    val any: List<String> by lazy {
        texts
            .map { (_, text) ->
                // those of `overdubApk { }` are for something else
                val own = text.substringAfter("publicKeys", "").substringBefore("overdubApk")
                KEY.findAll(own).map { it.groupValues[1] }.toList()
            }
            .firstOrNull { it.isNotEmpty() }
            .orEmpty()
    }

    val found: List<Found> by lazy {
        texts.mapNotNull { (path, text) ->
            val assignments = ASSIGNMENT.findAll(text).count()
            if (assignments == 0) return@mapNotNull null
            val matches = LIST.findAll(text).toList()
            // A property may supply part of a list, even after a literal assignment.
            if (matches.size != assignments) return@mapNotNull null
            val lists = matches.map { match ->
                KEY.findAll(match.value).map { it.groupValues[1] }.toList()
            }
            val isAdded = matches.any {
                it.groupValues[1].run { startsWith(".add") || this == "+=" }
            }
            val whole = if (isAdded) listOf(lists.flatten()) else lists
            Found(path, whole)
        }
    }

    private companion object {
        const val PLAIN = """["'][A-Za-z0-9+/]{87}=["']"""
        val KEY = Regex("""["']([A-Za-z0-9+/]{87}=)["']""")
        val ASSIGNMENT = Regex("""\bpublicKeys\s*(=(?!=)|\+=|\.(?:set|add|addAll|convention)\b)""")

        /**
         * A list of nothing but keys. What is added to it, or called on it, makes it another one.
         */
        val LIST =
            Regex(
                ASSIGNMENT.pattern +
                    """\s*\(?\s*""" +
                    """(?:(?:listOf|mutableListOf|arrayOf|setOf|emptyList)\s*(?:<\s*String\s*>)?\s*\(|\[)?\s*""" +
                    """(?:$PLAIN\s*,?\s*)*[)\]][)\]\s]*+(?![.+])"""
            )

        /** Strings come first, because `//` in an address or a key is no comment. */
        val STRING_OR_COMMENT =
            Regex(
                """("[^"\\\n]*+(?:\\.[^"\\\n]*+)*+"|'[^'\\\n]*+(?:\\.[^'\\\n]*+)*+')|//[^\n]*|/\*[\s\S]*?\*/"""
            )

        fun withoutComments(text: String) =
            STRING_OR_COMMENT.replace(text) { it.groups[1]?.value ?: " " }

        val SKIPPED = setOf("build", "node_modules", "src")
    }
}
