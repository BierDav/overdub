package at.quickme.overdub.cli

import java.io.File

/**
 * What only a store build can change and Overdub does not compare: the Xcode project and the module
 * of the Android app. Without this, "nothing changed" would be a promise that nobody has checked.
 */
internal class Unchecked(private val root: File) {
    private val git = Checkout(root)
    private val top by lazy { File(git.top) }

    /** Lines for the people who read the result of an update build. Empty if Git knows nothing. */
    fun notes(apps: List<KeptApp>): List<String> {
        if (git.top.isEmpty()) return emptyList()
        return apps
            .groupBy { it.release }
            .mapNotNull { (release, targets) -> note(release, targets) }
            .distinct()
    }

    private fun note(release: String, apps: List<KeptApp>): String? {
        val kinds =
            listOfNotNull(
                ::isOfXcode.takeIf { apps.any { it.target.isApple() } },
                ::isOfAndroidApp.takeIf { apps.any { it.target.startsWith("android") } },
            )
        fun List<String>.known() = filter { path -> kinds.any { it(path) } }
        if (git.isShallow)
            return "The Xcode project and the Android app are not checked, because Git has no history here. With actions/checkout, set fetch-depth: 0."
                .takeIf { git.files().known().isNotEmpty() }
        val since = git.lastCommitOf(apps.first().manifest)
        // The release is not in Git yet, so there is nothing to compare with.
        if (since.isEmpty()) return null
        val changed = git.changedSince(since).known()
        if (changed.isEmpty()) return null
        val more = if (changed.size > SHOWN) " and ${changed.size - SHOWN} more" else ""
        return "Only a store release can contain these files, and they changed since $release: " +
            changed.take(SHOWN).joinToString() +
            more
    }

    private fun String.isApple() = startsWith("ios") || startsWith("macos")

    private fun isOfXcode(path: String) =
        path.substringAfterLast('.') in XCODE ||
            path.substringAfterLast('/').startsWith("Podfile") ||
            XCODE_FOLDERS.any { "$it/" in path }

    private val androidApps = HashMap<File, Boolean>()

    /** Its build file applies the plugin for apps, also with a name from the version catalog. */
    private fun isOfAndroidApp(path: String): Boolean {
        var folder = File(top, path).parentFile
        while (folder != null && folder.startsWith(top)) {
            val builds = BUILD_FILES.map { File(folder, it) }.filter { it.isFile }
            if (builds.isNotEmpty())
                return androidApps.getOrPut(folder) {
                    builds.any { file ->
                        file.readLines().any { ANDROID_APP in it && "apply false" !in it }
                    }
                }
            folder = folder.parentFile
        }
        return false
    }

    private companion object {
        const val SHOWN = 5
        val XCODE =
            setOf(
                "entitlements",
                "h",
                "m",
                "mm",
                "pbxproj",
                "plist",
                "storyboard",
                "strings",
                "swift",
                "xcconfig",
                "xcprivacy",
                "xcstrings",
                "xib",
            )
        val XCODE_FOLDERS = listOf(".xcassets", ".xcodeproj", ".xcworkspace")
        val BUILD_FILES = listOf("build.gradle.kts", "build.gradle")
        val ANDROID_APP = Regex("android[.-]?application", RegexOption.IGNORE_CASE)
    }
}
