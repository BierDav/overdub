package at.quickme.overdub.compiler

import java.io.File

/**
 * One of the programs that JetBrains tests the Kotlin compiler with: its function `box` returns
 * "OK". Comments at the start say which compilers it is for.
 */
internal class BoxProgram(val path: String, private val source: String) {
    private fun directive(name: String): List<String> =
        Regex("(?m)^// *$name:(.*)$")
            .findAll(source)
            .flatMap { it.groupValues[1].split(',', ' ') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

    /** Why this suite cannot run the program, or null. */
    val skipped: String?
        get() {
            val targets = directive("TARGET_BACKEND")
            val ignored = IGNORING.flatMap(::directive)
            return when {
                Regex("(?m)^// *MODULE:").containsMatchIn(source) -> "several modules"
                Regex("(?m)^// *FILE: .*\\.java").containsMatchIn(source) -> "Java sources"
                "// WITH_REFLECT" in source -> "kotlin-reflect"
                targets.isNotEmpty() && targets.none { it in JVM } -> "another backend"
                ignored.any { it in JVM } -> "fails on the JVM without Overdub"
                "fun box()" !in source -> "no function box"
                else -> null
            }
        }

    /** Programs with the same compiler arguments can be compiled together. */
    val arguments: List<String> =
        directive("LANGUAGE").sorted().map { "-XXLanguage:$it" } +
            directive("OPT_IN").sorted().map { "-opt-in=$it" }

    /**
     * Writes the source files into [dir]. With [inPackage] all of it moves into that package, so
     * that many programs fit into one module.
     *
     * @return the name of the class that contains `box`
     */
    fun write(dir: File, inPackage: String?): String {
        var main = ""
        val text = source.replace("OPTIONAL_JVM_INLINE_ANNOTATION", "@JvmInline")
        val parts = text.split(Regex("(?m)^// *FILE: *"))
        val files =
            if (parts.size == 1) listOf("Main.kt" to text)
            else
                parts.drop(1).map { it.substringBefore('\n').trim() to it.substringAfter('\n', "") }
        for ((name, code) in files) {
            val file = File(dir, name).apply { parentFile.mkdirs() }
            file.writeText(if (inPackage == null) code else moved(code, inPackage))
            if ("fun box()" in code) main = className(name, code, inPackage)
        }
        return main
    }

    private fun className(file: String, code: String, inPackage: String?): String {
        val facade =
            file
                .substringAfterLast('/')
                .removeSuffix(".kt")
                .replace(Regex("\\W"), "_")
                .replaceFirstChar { if (it.isDigit()) "_$it" else it.uppercase() } + "Kt"
        val name = Regex("@file:JvmName\\(\"(\\w+)\"\\)").find(code)?.groupValues?.get(1) ?: facade
        val own = PACKAGE.find(code)?.groupValues?.get(1)
        return listOfNotNull(inPackage, own, name).joinToString(".")
    }

    private fun moved(code: String, to: String): String {
        val imports =
            IMPORT.replace(code) { m ->
                val name = m.groupValues[1]
                if (name.substringBefore('.') in LIBRARIES) m.value else "import $to.$name"
            }
        if (PACKAGE.containsMatchIn(imports))
            return PACKAGE.replace(imports) { "package $to.${it.groupValues[1]}" }
        // behind the comments and file annotations at the start
        var at = 0
        while (true) {
            val rest = imports.substring(at)
            at += LEADING.matchAt(rest, 0)?.value?.length?.takeIf { it > 0 } ?: break
        }
        return imports.substring(0, at) + "package $to\n" + imports.substring(at)
    }

    private companion object {
        val JVM = setOf("ANY", "JVM", "JVM_IR")
        val IGNORING =
            listOf(
                "IGNORE_BACKEND",
                "IGNORE_BACKEND_K2",
                "IGNORE_BACKEND_FIR",
                "DONT_TARGET_EXACT_BACKEND",
            )
        val LIBRARIES = setOf("helpers", "java", "javax", "kotlin", "kotlinx", "org", "sun")
        val PACKAGE = Regex("(?m)^package +([\\w.`]+) *;?")
        val IMPORT = Regex("(?m)^import +([\\w.`]+)")
        val LEADING =
            Regex(
                "\\s+|//[^\n]*(\n|$)|/\\*[\\s\\S]*?\\*/|@file: ?(\\[[^\\]]*]|[\\w.]+(\\([^)]*\\))?)"
            )
    }
}
