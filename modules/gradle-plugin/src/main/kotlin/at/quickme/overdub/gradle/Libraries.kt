package at.quickme.overdub.gradle

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipInputStream
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider

/**
 * Lists what is in the app besides the Kotlin code of this module. The compiler makes the list a
 * part of the ID of a store build, so it has to be there before.
 *
 * @param files Java sources and resources, see [linesOf]
 * @param project the names of the files start from its folder
 */
internal class WriteContents(
    private val out: Provider<RegularFile>,
    private val libraries: Provider<List<Library>>,
    private val files: FileCollection,
    project: Project,
) : Action<Task> {
    private val folder = project.projectDir
    // Modules do not have to lie below the project, and builds can include each other. Gradle does
    // not tell which builds an included one includes itself.
    private val sources =
        generateSequence(project.gradle) { it.parent }
            .flatMap { build ->
                build.rootProject.allprojects.map { it.projectDir } +
                    build.includedBuilds.map { it.projectDir }
            }
            .toSet()

    override fun execute(task: Task) {
        val others =
            files
                .filter { it.isFile }
                .map {
                    val path = it.relativeTo(folder).invariantSeparatorsPath
                    Library("$FILE$path'", it)
                }
        val file = out.get().asFile
        file.parentFile.mkdirs()
        val lines = linesOf(libraries.get() + others, SourceFolders(sources))
        file.writeText(lines.joinToString("") { it + "\n" })
    }
}

/** Puts the list next to the manifest. Before, the compile task would have deleted it there. */
internal class KeepContents(
    private val contents: Provider<RegularFile>,
    private val kept: Provider<RegularFile>,
) : Action<Task> {
    override fun execute(task: Task) {
        contents.get().asFile.copyTo(kept.get().asFile, overwrite = true)
    }
}

/**
 * Refuses an update if the installed app contains other libraries, Java classes or resources.
 *
 * @param output of the compile task. It gets the reasons, see [CheckUpdate]. Without it, for hot
 *   reload, the build fails at once, but not because of a file: the running app keeps its old one.
 */
internal class CompareContents(
    private val installed: Provider<RegularFile>,
    private val contents: Provider<RegularFile>,
    private val output: Provider<Directory>?,
) : Action<Task> {
    override fun execute(task: Task) {
        val dir = output?.get()?.asFile
        fun lines(file: Provider<RegularFile>) =
            file.get().asFile.readLines().filter { dir != null || !it.startsWith(FILE) }
        val changes = libraryChanges(lines(installed), lines(contents))
        if (changes.isEmpty()) return
        if (dir == null)
            throw GradleException(
                "Overdub: libraries changed since the store build:\n" +
                    changes.joinToString("\n") { "  $it" }
            )
        File(dir, CheckUpdate.UPDATE).delete()
        val refused = File(dir, CheckUpdate.REFUSED)
        // the compiler may have found more, often because of the libraries
        val others = if (refused.exists()) refused.readText() else ""
        refused.writeText(
            changes.joinToString("") {
                val what = if (it.startsWith(FILE)) "files" else "libraries"
                "$what changed since the store build: $it\n"
            } + others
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
                .onFail { _, e -> throw e }
                .mapNotNull { name(it.relativeTo(library).invariantSeparatorsPath) }
                .toSet()
        library.isFile && library.extension in setOf("jar", "aar") ->
            library.inputStream().buffered().use { names(ZipInputStream(it)) }
        else -> emptySet()
    }
}

/**
 * Something that is in the app besides the Kotlin code of the module.
 *
 * @property name like `group:name:version`, `project ':name'`, `plain.jar` or `file 'src/…'`
 * @property file what is in it, if [name] does not say so: another module of the build, or a file
 * @property packed the file of a library from a repository. The same version can have another
 *   content, for example in `mavenLocal`.
 */
internal class Library(
    val name: String,
    val file: File?,
    val jar: File? = null,
    val packed: File? = null,
) : java.io.Serializable {
    val input: File?
        get() = file ?: jar ?: packed
}

/** One line for every library, with a digest of those whose name stays the same if they change. */
internal fun linesOf(
    libraries: List<Library>,
    folders: SourceFolders = SourceFolders(),
): List<String> =
    libraries
        .groupBy { it.name }
        .toSortedMap()
        .map { (name, group) ->
            val jar = group.singleOrNull()?.jar
            if (jar != null) return@map "$name jar=" + digestOfFile(jar)
            val packed = group.mapNotNull { it.packed }.map { Digests.of(it) }
            if (packed.isNotEmpty())
                return@map name + PACKED + sha256(packed.sorted().joinToString())
            val contents =
                group
                    .mapNotNull { it.file }
                    .map { if (name.startsWith(FILE)) digestOfFile(it) else digestOf(it, folders) }
                    .sorted()
            if (contents.isEmpty()) name else name + DIGEST + sha256(contents.joinToString())
        }

/** Hot reload compiles again and again, but the libraries stay. */
private object Digests {
    private val known = ConcurrentHashMap<List<Any>, String>()

    fun of(library: File): String =
        if (library.isDirectory) digestOf(library)
        else
            known.getOrPut(listOf(library, library.length(), library.lastModified())) {
                digestOf(library)
            }
}

/** The app gets a resource as it is, so every byte counts, also of a ZIP file. */
private fun digestOfFile(file: File): String =
    // Git may have changed the line ends, and Java does not care.
    if (file.extension == "java") sha256(file.readText().replace("\r\n", "\n"))
    else file.inputStream().buffered().use(::sha256)

/**
 * What is in a JAR, AAR, KLIB or ZIP file or a directory. The same code gives the same digest on
 * every computer: when a file was packed and where the source was does not count.
 */
internal fun digestOf(library: File, folders: SourceFolders = SourceFolders()): String {
    fun digest(path: String, content: InputStream): String {
        if (!isTextTable(path)) return sha256(content)
        val table = content.readBytes()
        return sha256((textsWithoutRoot(table, folders) ?: table).inputStream())
    }
    fun names(zip: ZipInputStream): List<String> = buildList {
        for (entry in generateSequence { zip.nextEntry }) if (counts(entry.name))
            add(
                entry.name +
                    if (entry.name.endsWith(".jar")) names(ZipInputStream(zip)).sorted().toString()
                    else digest(entry.name, zip)
            )
    }
    return sha256(
        when {
                library.isDirectory ->
                    library
                        .walkTopDown()
                        .onFail { _, e -> throw e }
                        .filter { it.isFile }
                        .map { it.relativeTo(library).invariantSeparatorsPath to it }
                        .filter { (path, _) -> counts(path) }
                        .map { (path, file) ->
                            path + file.inputStream().buffered().use { digest(path, it) }
                        }
                        .toList()
                // Kotlin only warns about a file that is not there, so no error here.
                !library.exists() -> emptyList()
                library.extension in setOf("jar", "aar", "klib", "zip") ->
                    library.inputStream().buffered().use { names(ZipInputStream(it)) }
                else -> listOf(library.inputStream().buffered().use(::sha256))
            }
            .sorted()
            .joinToString("\n")
    )
}

/**
 * Not directories and manifests. In a KLIB, `manifest` has the versions of its libraries, and the
 * files `*.knf` say where the source was.
 */
private fun counts(path: String) =
    !path.endsWith("/") &&
        !path.endsWith("META-INF/MANIFEST.MF") &&
        path != "default/manifest" &&
        !(path.startsWith("default/") && path.endsWith(".knf"))

private fun sha256(text: String) = sha256(text.byteInputStream())

private fun sha256(content: InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(1 shl 16)
    while (true) {
        val size = content.read(buffer)
        if (size < 0) return digest.digest().toHexString()
        digest.update(buffer, 0, size)
    }
}

private val JAR = Regex("[^: ]+:[^: ]+:[^: ]+ jar=[0-9a-f]{64}")
private const val DIGEST = " sha256:"
private const val PACKED = " packed="
private const val FILE = "file '"

/** Both lists have entries like `group:name:version` or `project ':name' sha256:…`. */
internal fun libraryChanges(old: List<String>, new: List<String>): List<String> {
    fun separator(line: String) = if (DIGEST in line) DIGEST else ":"
    fun versions(l: List<String>) =
        l.filter { it.isNotBlank() }
            .groupBy(
                { it.substringBeforeLast(separator(it)) },
                { separator(it) + it.substringAfterLast(separator(it), "") },
            )
            .mapValues { (_, v) -> v.sorted().joinToString("") }
    fun shown(version: String) =
        version
            .takeIf { DIGEST !in it }
            ?.substringBefore(" jar=")
            ?.substringBefore(PACKED)
            .orEmpty()
    val a = versions(old)
    val b = versions(new)
    // Only the very same JVM bytes under the same module coordinates may change version.
    fun jar(name: String, version: String) =
        if (JAR.matches(name + version)) version.substringAfter(" jar=") else null
    return (a.keys + b.keys).sorted().mapNotNull { name ->
        val x = a[name]
        val y = b[name]
        when {
            x == y -> null
            x == null -> "$name${shown(y.orEmpty())} is new"
            y == null -> "$name${shown(x)} was removed"
            jar(name, x) != null && jar(name, x) == jar(name, y) -> null
            shown(x) == shown(y) ->
                "$name has other ${if (name.startsWith("project ")) "code" else "content"}"
            else -> "$name: ${shown(x).removePrefix(":")} -> ${shown(y).removePrefix(":")}"
        }
    }
}
