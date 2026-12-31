package at.quickme.overdub.cli

import java.io.File

/**
 * What only a store build can change and Overdub does not compare: the Xcode project and the module
 * of the Android app. Without this, "nothing changed" would be a promise that nobody has checked.
 */
internal class Unchecked(private val root: File) {
    private val git = Checkout(root)
    private val top by lazy { File(git.top) }
    private val files by lazy { git.files() }

    /** Lines for the people who read the result of an update build. */
    fun notes(apps: List<KeptApp>): List<String> {
        val kinds = apps.groupBy { kindOf(it.target) }.filterKeys { it != null }
        if (kinds.isEmpty()) return emptyList()
        val names = kinds.keys.filterNotNull().distinct().joinToString(" or ") { it.text }
        val problem = "Overdub could not check what changed in $names, because "
        if (git.top.isEmpty()) return listOf(problem + "Git gives no answer in this folder.")
        val known = kinds.keys.filterNotNull()
        if (git.isShallow)
            return listOf(
                    problem +
                        "this clone does not have the full history. With actions/checkout, set fetch-depth: 0."
                )
                .filter { files.any { path -> known.any { it.has(path) } } }
        // Often a file has changed since all of the releases.
        val releases = LinkedHashMap<List<String>, LinkedHashSet<String>>()
        for ((release, targets) in apps.groupBy { it.release }) {
            val changed = targets.flatMap(::changed).distinct().sorted()
            if (changed.isNotEmpty()) releases.getOrPut(changed, ::LinkedHashSet).add(release)
        }
        return releases.map { (changed, since) ->
            val more = if (changed.size > SHOWN) " and ${changed.size - SHOWN} more" else ""
            "Not in any update, because only a store release can contain them. Changed since " +
                "${since.joinToString()}: ${changed.take(SHOWN).joinToString().printable()}$more"
        }
    }

    /** A line break in the name of a file could start a command for GitHub Actions. */
    private fun String.printable() = map { if (it.isISOControl()) '?' else it }.joinToString("")

    /** Each target has a manifest of its own, which can come from another computer and commit. */
    private fun changed(app: KeptApp): List<String> {
        val kind = kindOf(app.target) ?: return emptyList()
        // Without a commit the release is not in Git yet, so there is nothing to compare with.
        val since =
            git.lastChangeOf(app.manifest).ifEmpty {
                return emptyList()
            }
        return git.changedSince(since).filter { kind.has(it) }
    }

    private class Kind(val text: String, val has: (String) -> Boolean)

    private val xcode = Kind("the Xcode project", ::isOfXcode)
    private val android = Kind("the module of the Android app", ::isOfAndroidApp)

    private fun kindOf(target: String) =
        when {
            target.startsWith("ios") || target.startsWith("macos") -> xcode
            target.startsWith("android") -> android
            else -> null
        }

    /** The folders with an Xcode project, but not one that has Gradle modules in it, too. */
    private val xcodeFolders by lazy {
        files
            .filter { XCODE_PROJECT in it }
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
