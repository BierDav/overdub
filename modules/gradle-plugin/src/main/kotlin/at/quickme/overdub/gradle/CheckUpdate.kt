package at.quickme.overdub.gradle

import java.io.File
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Task
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/**
 * Fails if a change cannot be an update. The compile task only writes down the reasons, because the
 * code itself is fine. So `overdub update`, which turns this task off, knows: if Gradle fails, then
 * not because of a change that needs a store release.
 */
@DisableCachingByDefault(because = "reads a small file")
abstract class CheckUpdate : DefaultTask() {
    /** Has [UPDATE] or [REFUSED], or none of them if Kotlin skips the target on this computer. */
    @get:Internal abstract val output: DirectoryProperty

    @get:Internal abstract val target: Property<String>

    @TaskAction
    fun check() {
        val refused = File(output.get().asFile, REFUSED)
        if (refused.exists())
            throw GradleException(
                "Overdub: this change cannot be an update for ${target.get()}. Undo it or ship a " +
                    "new store build:\n" +
                    refused.readLines().joinToString("\n") { "  $it" }
            )
        if (!File(output.get().asFile, UPDATE).exists())
            return logger.warn("Overdub: ${target.get()} cannot be built on this computer")
        val report = File(output.get().asFile, REPORT)
        if (report.exists())
            for (line in report.readLines().map { it.trim() }.distinct()) if (
                line.startsWith("warning: ")
            )
                logger.warn("w: Overdub, ${target.get()}: ${line.removePrefix("warning: ")}")
    }

    internal companion object {
        const val UPDATE = "update.ovd"
        /** One reason in each line. */
        const val REFUSED = "refused.txt"
        /** What is in the update. A line with `warning:` is for the developer. */
        const val REPORT = "report.txt"
    }
}

/**
 * Without a kept release, `overdubUpdate` would do nothing and look as if all was well.
 *
 * @param updates of all targets. Those that the release does not have are from another one.
 */
internal class RequireRelease(
    private val mode: Provider<OverdubMode>,
    private val release: Provider<Directory>,
    private val updates: Provider<Directory>,
) : Action<Task> {
    override fun execute(task: Task) {
        if (mode.get() != OverdubMode.PATCH)
            throw GradleException("Overdub: updates need -Poverdub.mode=patch")
        val dir = release.get().asFile
        if (dir.list().isNullOrEmpty())
            throw GradleException(
                "Overdub: there is no $dir. An update needs the files that `overdubRelease` has " +
                    "kept of the build in the store."
            )
        for (update in updates.get().asFile.listFiles().orEmpty()) if (
            !File(dir, "${update.name}.manifest").exists()
        )
            update.deleteRecursively()
    }
}
