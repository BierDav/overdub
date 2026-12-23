package at.quickme.overdub.gradle

import java.io.File
import java.util.zip.ZipInputStream
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider

/** Records the libraries of a store build next to its manifest. */
internal class WriteLibraries(
    private val file: Provider<RegularFile>,
    private val libraries: Provider<List<String>>,
) : Action<Task> {
    override fun execute(task: Task) {
        val out = file.get().asFile
        out.parentFile.mkdirs()
        out.writeText(libraries.get().joinToString("") { it + "\n" })
    }
}

/** Refuses an update that was compiled against other libraries than the installed app contains. */
internal class CompareLibraries(
    private val file: Provider<RegularFile>,
    private val libraries: Provider<List<String>>,
) : Action<Task> {
    override fun execute(task: Task) {
        val changes = libraryChanges(file.get().asFile.readLines(), libraries.get())
        if (changes.isNotEmpty())
            throw GradleException(
                "Overdub: libraries changed since the store build. An update cannot contain them, " +
                    "so undo the change or ship a new store build:\n" +
                    changes.joinToString("\n") { "  $it" }
            )
    }
}

/**
 * Lists the packages of libraries that the code is only compiled against. The finished app may not
 * contain them, so the store build must not offer them to updates.
 */
internal class WriteCompileOnlyPackages(
    private val file: Provider<RegularFile>,
    private val libraries: Provider<List<File>>,
) : Action<Task> {
    override fun execute(task: Task) {
        val out = file.get().asFile
        out.parentFile.mkdirs()
        out.writeText(
            libraries.get().flatMap(::packagesOf).toSortedSet().joinToString("") { it + "\n" }
        )
    }
}

/** The packages of the classes in a JAR or AAR file or a directory. */
internal fun packagesOf(library: File): Set<String> {
    fun name(path: String) =
        path
            .takeIf { it.endsWith(".class") && '/' in it && !it.startsWith("META-INF/") }
            ?.substringBeforeLast('/')
            ?.replace('/', '.')
    fun names(zip: ZipInputStream): Set<String> = buildSet {
        for (entry in generateSequence { zip.nextEntry }) {
            if (entry.name == "classes.jar") addAll(names(ZipInputStream(zip)))
            else name(entry.name)?.let { add(it) }
        }
    }
    return when {
        library.isDirectory ->
            library
                .walkTopDown()
                .mapNotNull { name(it.relativeTo(library).invariantSeparatorsPath) }
                .toSet()
        library.isFile && library.extension in setOf("jar", "aar") ->
            library.inputStream().buffered().use { names(ZipInputStream(it)) }
        else -> emptySet()
    }
}

/** Both lists have entries like `group:name:version` or `project :name`. */
internal fun libraryChanges(old: List<String>, new: List<String>): List<String> {
    fun versions(l: List<String>) =
        l.filter { it.isNotBlank() }
            .groupBy({ it.substringBeforeLast(':') }, { it.substringAfterLast(':') })
            .mapValues { (_, v) -> v.sorted().joinToString() }
    val a = versions(old)
    val b = versions(new)
    return (a.keys + b.keys).sorted().mapNotNull { name ->
        val x = a[name]
        val y = b[name]
        when {
            x == y -> null
            x == null -> "$name:$y is new"
            y == null -> "$name:$x was removed"
            else -> "$name: $x -> $y"
        }
    }
}
