package at.quickme.overdub.cli

import java.io.File
import java.nio.file.FileSystems
import java.nio.file.Path
import java.nio.file.PathMatcher

/**
 * What only a store build can change and Overdub does not compare: the Xcode project and the module
 * of the Android app. Without this, "nothing changed" would be a promise that nobody has checked.
 *
 * @param own patterns for more files of this app, below the folder of the repository
 */
internal class Unchecked(private val root: File, own: List<String> = emptyList()) {
    private val git = Checkout(root)
    private val top by lazy { File(git.top) }
    private val files by lazy { git.files() }

    /** Lines for the people who read the result of an update build. */
    fun notes(apps: List<KeptApp>): List<String> {
        val known = apps.flatMap { kindsOf(it.target) }.distinct()
        if (known.isEmpty()) return emptyList()
        val names = known.joinToString(" or ") { it.text }
        val problem = "Overdub could not check what changed in $names, because "
        if (git.top.isEmpty()) return listOf(problem + "Git gives no answer in this folder.")
        if (git.isShallow)
            return listOf(
                    problem +
                        "this clone does not have the full history. With actions/checkout, set fetch-depth: 0."
                )
                .filter { files.any { path -> known.any { it.has(path) } } } + unused()
        // Often a file has changed since all of the releases.
        val releases = LinkedHashMap<List<String>, LinkedHashSet<String>>()
        val unknown = LinkedHashSet<String>()
        val replaced = LinkedHashSet<String>()
        for ((release, targets) in apps.groupBy { it.release }) {
            val checked = targets.filter { kindsOf(it.target).isNotEmpty() }
            if (checked.any(::hasLostCommit)) replaced += release
            val answers = checked.map(::changed)
            if (null in answers) unknown += release
            val changed = answers.filterNotNull().flatten().distinct().sorted()
            if (changed.isNotEmpty()) releases.getOrPut(changed, ::LinkedHashSet).add(release)
        }
        val notes = buildList {
            if (unknown.isNotEmpty())
                add(problem + "Git does not have the commit of ${unknown.joinToString()}.")
            val rest = replaced - unknown
            if (rest.isNotEmpty())
                add(
                    "Git does not have the commit of the store build of ${rest.joinToString()}, perhaps " +
                        "because of a squash. So Overdub compares $names with the commit that " +
                        "brought the files of the release, and does not see a change before that. " +
                        "Write a commit with the same code into the .commit file of the release."
                )
            addAll(unused(releases.keys.flatten()))
        }
        return notes +
            releases.map { (changed, since) ->
                val more = if (changed.size > SHOWN) " and ${changed.size - SHOWN} more" else ""
                "Not in any update, because only a store release can contain them. Changed since " +
                    "${since.joinToString()}: ${changed.take(SHOWN).joinToString().printable()}$more"
            }
    }

    /** A line break in the name of a file could start a command for GitHub Actions. */
    private fun String.printable() = map { if (it.isISOControl()) '?' else it }.joinToString("")

    /** Each target has a manifest of its own, which can come from another computer and commit. */
    private fun changed(app: KeptApp): List<String>? {
        val since =
            commitOf(app).ifEmpty {
                return null
            }
        val kinds = kindsOf(app.target)
        return git.changedSince(since)?.filter { path -> kinds.any { it.has(path) } }
    }

    private fun builtFrom(app: KeptApp) = app.commit.takeIf { it.isFile }?.readText()?.trim()

    private fun hasLostCommit(app: KeptApp) = builtFrom(app)?.let(git::knows) == false

    /**
     * The files of the release often come to Git later than what is in the store, so the commit of
     * the build is better than theirs.
     *
     * @return empty if a release is not in Git yet, so there is nothing to compare with
     */
    private fun commitOf(app: KeptApp): String =
        builtFrom(app)?.takeIf(git::knows) ?: git.lastChangeOf(app.manifest)

    private class Kind(val text: String, val has: (String) -> Boolean)

    private val xcode = Kind("the Xcode project", ::isOfXcode)
    private val android = Kind("the module of the Android app", ::isOfAndroidApp)

    private val patterns = own.associateWith { pattern ->
        // as in a .gitignore, `**/` is also the top itself
        listOf(pattern, pattern.removePrefix("**/")).distinct().map {
            FileSystems.getDefault().getPathMatcher("glob:$it")
        }
    }

    private fun List<PathMatcher>.fit(path: String) = any { it.matches(Path.of(path)) }

    /** With a mistake in it, a pattern would never name anything. */
    private fun unused(changed: List<String> = emptyList()) =
        patterns
            .filterValues { all -> (files + changed).none { all.fit(it) } }
            .keys
            .map { pattern ->
                "--store-file '$pattern' fits no file in Git. The pattern starts at the top of the " +
                    "repository. For all files in a folder, write 'folder/**'."
            }

    private val more =
        patterns.values
            .flatten()
            .takeIf { it.isNotEmpty() }
            ?.let { all ->
                Kind("your own files") { all.fit(it) }
            }

    private fun kindsOf(target: String) =
        listOfNotNull(
            when {
                target.startsWith("ios") || target.startsWith("macos") -> xcode
                target.startsWith("android") -> android
                else -> null
            },
            more,
        )

    /** What XcodeGen or Tuist makes the project from. Then the project itself is not in Git. */
    private fun isXcodeSource(path: String): Boolean {
        val name = path.substringAfterLast('/')
        val file = File(top, path)
        return name == "Project.swift" ||
            (name == "project.yml" || name == "project.yaml") &&
                (if (file.isFile) file.readText() else git.deleted(path)).lines().any {
                    it.startsWith("targets:")
                }
    }

    /** The folders with an Xcode project, but not one that has Gradle modules in it, too. */
    private val xcodeFolders by lazy {
        files
            .filter { XCODE_PROJECT in it || isXcodeSource(it) }
            .map { it.substringBefore(XCODE_PROJECT).substringBeforeLast('/', "") }
            .distinct()
            .filter { folder ->
                folder.isNotEmpty() &&
                    !root.startsWith(File(top, folder)) &&
                    files.none {
                        it.startsWith("$folder/") && it.substringAfterLast('/') in BUILD_FILES
                    }
            }
    }

    private fun isOfXcode(path: String) =
        path.substringAfterLast('.') in XCODE ||
            path.substringAfterLast('/').startsWith("Podfile") ||
            XCODE_PARTS.any { it in path } ||
            isXcodeSource(path) ||
            xcodeFolders.any { path.startsWith("$it/") }

    private val androidApps = HashMap<File, Boolean>()

    private fun isOfAndroidApp(path: String): Boolean {
        if (TESTS.any { it in path }) return false
        var folder = File(top, path).parentFile
        while (folder != null && folder.startsWith(top)) {
            val builds = BUILD_FILES.map { File(folder, it) }.filter { it.isFile }
            if (builds.isNotEmpty())
                return androidApps.getOrPut(folder) { isAndroidApp(folder, builds) }
            folder = folder.parentFile
        }
        return false
    }

    /**
     * The plugin for apps can have any name in a version catalog, or be in another plugin. But
     * somebody can start an app.
     */
    private fun isAndroidApp(module: File, builds: List<File>): Boolean {
        val manifest = File(module, "src/main/AndroidManifest.xml")
        return manifest.isFile && "android.intent.action.MAIN" in manifest.readText() ||
            builds.any { file ->
                file.readLines().any { ANDROID_APP in it && "apply false" !in it }
            }
    }

    private companion object {
        const val SHOWN = 5
        const val XCODE_PROJECT = ".xcodeproj/"

        /** In a project whose folder has everything in it, or in a package beside it. */
        val XCODE =
            setOf(
                "entitlements",
                "h",
                "m",
                "mm",
                "plist",
                "storyboard",
                "strings",
                "swift",
                "xcconfig",
                "xcprivacy",
                "xcstrings",
                "xib",
            )
        val XCODE_PARTS = listOf(".xcassets/", XCODE_PROJECT, ".xcworkspace/", ".xcdatamodeld/")
        val BUILD_FILES = listOf("build.gradle.kts", "build.gradle")
        val TESTS = listOf("/src/test/", "/src/androidTest/")
        val ANDROID_APP =
            Regex(
                """\b(alias\s*\(\s*[\w.]*|id\s*\(?\s*["'][\w.]*)android\.?application""",
                RegexOption.IGNORE_CASE,
            )
    }
}
