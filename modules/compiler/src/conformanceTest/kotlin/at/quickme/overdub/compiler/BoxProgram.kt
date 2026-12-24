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

    /** @param isLibrary whether it is in another module, which the one with `box` uses */
    private class SourceFile(val name: String, val code: String, val isLibrary: Boolean)

    private val files: List<SourceFile> = run {
        val text = source.replace("OPTIONAL_JVM_INLINE_ANNOTATION", "@JvmInline")
        fun split(code: String, name: String) =
            code.split(Regex("(?m)^// *$name: *")).let { parts ->
                parts.drop(1).map {
                    it.substringBefore('\n').trim() to it.substringAfter('\n', "")
                }
            }
        fun sources(code: String, isLibrary: Boolean, otherwise: String) =
            split(code, "FILE")
                .ifEmpty { listOf(otherwise to code) }
                .map { (name, code) -> SourceFile(name, code, isLibrary) }
        val modules = split(text, "MODULE")
        val inOne = sources(text, false, "Main.kt")
        when {
            modules.size == 2 ->
                sources(modules[0].second, true, "Lib.kt") +
                    sources(modules[1].second, false, "Main.kt")
            // Kotlin's own tests also compile all but the last file of these on their own
            path.startsWith(INLINE) && inOne.size > 1 ->
                inOne.map { SourceFile(it.name, it.code, it !== inOne.last()) }
            else -> inOne
        }
    }

    /** Whether the program consists of two modules, of which one uses the other. */
    val hasLibrary = files.any { it.isLibrary }

    /** Why this suite cannot run the program, or null. */
    val skipped: String?
        get() {
            val targets = directive("TARGET_BACKEND")
            val ignored = IGNORING.flatMap(::directive)
            return when {
                Regex("(?m)^// *MODULE:").containsMatchIn(source) && !isPair() ->
                    "several modules in another form"
                hasLibrary && files.none { !it.isLibrary && "fun box()" in it.code } ->
                    "box is in the first of two modules"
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

    private fun isPair(): Boolean {
        val heads =
            Regex("(?m)^// *MODULE: *(.*)$").findAll(source).map { it.groupValues[1].trim() }
        val (first, second) = heads.toList().takeIf { it.size == 2 } ?: return false
        return second.replace(" ", "").substringAfter('(', "") == "$first)"
    }

    /**
     * Writes the source files into [dir], those of the other module into [library]. With
     * [inPackage] all of it moves into that package, so that many programs fit into one module.
     *
     * @return the name of the class that contains `box`
     */
    fun write(dir: File, library: File, inPackage: String?): String {
        var main = ""
        for (f in files) {
            val file = File(if (f.isLibrary) library else dir, f.name)
            file.parentFile.mkdirs()
            file.writeText(if (inPackage == null) f.code else moved(f.code, inPackage))
            if ("fun box()" in f.code) main = className(f.name, f.code, inPackage)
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

    companion object {
        /** Where the programs for inline functions are. */
        const val INLINE = "boxInline"
        private val JVM = setOf("ANY", "JVM", "JVM_IR")
        private val IGNORING =
            listOf(
                "IGNORE_BACKEND",
                "IGNORE_BACKEND_K2",
                "IGNORE_BACKEND_FIR",
                "DONT_TARGET_EXACT_BACKEND",
            )
        private val LIBRARIES = setOf("helpers", "java", "javax", "kotlin", "kotlinx", "org", "sun")
        private val PACKAGE = Regex("(?m)^package +([\\w.`]+) *;?")
        private val IMPORT = Regex("(?m)^import +([\\w.`]+)")
        private val LEADING =
            Regex(
                "\\s+|//[^\n]*(\n|$)|/\\*[\\s\\S]*?\\*/|@file: ?(\\[[^\\]]*]|[\\w.]+(\\([^)]*\\))?)"
            )
    }
}
