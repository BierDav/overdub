package at.quickme.overdub.gradle

import java.io.File
import java.io.IOException
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/** Keeps what updates of a store build need: its manifest and the list of its libraries. */
@DisableCachingByDefault(because = "copies two small files")
abstract class KeepRelease : DefaultTask() {
    /** Missing if Kotlin skips the target, like those for iOS on anything but a Mac. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val libraries: RegularFileProperty

    /** The manifests of the other modules that updates can change, by path of the module. */
    @get:Internal abstract val modules: MapProperty<String, File>

    /** Belongs to the user, who commits it. */
    @get:Internal abstract val releases: DirectoryProperty

    @get:Internal abstract val release: Property<String>

    @get:Internal abstract val target: Property<String>

    /** Those that the store build trusts, so that `overdub publish` can check its key. */
    @get:Internal abstract val publicKeys: ListProperty<String>

    @get:Internal abstract val server: Property<String>

    @TaskAction
    fun keep() {
        val dir = releases.dir(release).get().asFile
        val kept = File(dir, "${target.get()}.manifest")
        val new = manifest.get().asFile
        if (!new.exists()) {
            logger.warn(
                "Overdub: ${target.get()} cannot be built on this computer, so nothing is kept " +
                    "for it. Its updates need `overdubRelease` from a computer that can."
            )
            return
        }
        if (kept.exists() && buildOf(kept) != buildOf(new))
            throw GradleException(
                "Overdub: $kept belongs to another build of ${release.get()}. If that one is in " +
                    "the store, its updates need this file: set a new `release`. If nobody has " +
                    "it, delete the file and run this task again."
            )
        (modules.get().values + new).forEach(::checkPlugin)
        keepKeys(File(dir, "keys"))
        val isNew = !kept.exists()
        dir.mkdirs()
        // `overdub share --live` may have been here before, and Git would not see the files.
        File(dir, ".gitignore").delete()
        new.copyTo(kept, overwrite = true)
        // Also without any: keys that come later are not in this build.
        File(dir, "keys").writeText(publicKeys.get().joinToString("") { "$it\n" })
        libraries.get().asFile.copyTo(File(dir, "${target.get()}.libraries"), overwrite = true)
        for ((path, file) in modules.get()) file.copyTo(
            File(dir, "${AppModules.folderOf(path)}/${file.name}"),
            overwrite = true,
        )
        // The same build again, from a later commit, does not change what is in the store.
        val commit = commitOf(dir)
        val source = File(dir, "${target.get()}.commit")
        if (isNew) {
            if (commit == null) {
                source.delete()
                logger.warn(
                    "Overdub: something is not committed, or Git gives no answer, so " +
                        "${release.get()} does not know the commit of this build. `overdub update` " +
                        "can then miss a change in the Xcode project or the Android app. If this " +
                        "build goes to the store, commit everything, delete $kept and run this " +
                        "task again."
                )
            } else source.writeText(commit + "\n")
        } else if (commit != null && source.isFile && source.readText().trim() != commit)
            logger.lifecycle(
                "Overdub: $source still has the commit of the first build. If this one is in the " +
                    "store instead, write $commit into it."
            )
        logger.lifecycle("Overdub: keep $dir in Git, updates of ${release.get()} need it")
    }

    private fun keepKeys(kept: File) {
        val keys = publicKeys.get().also(PublicKeys::check)
        when (keys.size) {
            0 ->
                logger.warn(
                    "Overdub: ${release.get()} takes no updates, because overdub { } has no " +
                        "publicKeys. Set them before you ship, or pass them to OverdubApp.start. " +
                        "`overdub publish` can only check its key against those in the build file."
                )
            1 ->
                logger.warn(
                    "Overdub: ${release.get()} trusts only one key. If it is lost, this release " +
                        "can never be updated again, and if somebody steals it, you cannot stop " +
                        "them. Add the second one of `overdub keygen` before you ship."
                )
        }
        if (keys.isNotEmpty() && server.orNull.isNullOrBlank())
            logger.warn(
                "Overdub: ${release.get()} asks nobody for updates, because overdub { } has no " +
                    "server. Set it before you ship, unless you pass it to OverdubApp.start or use " +
                    "Updates.accept."
            )
        if (isLocal(server.orNull.orEmpty()))
            logger.warn(
                "Overdub: ${release.get()} asks ${server.get()} for updates, which is only for " +
                    "tests: on another device nobody answers there. Set the real server before " +
                    "you ship."
            )
        if (kept.exists() && kept.readLines().filter { it.isNotBlank() } != keys)
            throw GradleException(
                "Overdub: $kept has other keys than overdub { publicKeys }. If the build with " +
                    "those is in the store, it will never trust the new ones: set a new " +
                    "`release`. If nobody has it, delete the file and run this task again."
            )
    }

    /**
     * The commit that this build is from. `overdub update` names what has changed since then in the
     * parts of the app that no update can change.
     *
     * @return null without Git, or if something is not committed
     */
    private fun commitOf(folder: File): String? {
        fun git(vararg words: String): String? =
            try {
                val process =
                    ProcessBuilder("git", *words)
                        .directory(folder)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                val text = process.inputStream.bufferedReader().readText().trim()
                text.takeIf { process.waitFor() == 0 }
            } catch (_: IOException) {
                null
            }
        // This task has just written the files in the folder itself.
        val others = arrayOf("--", ":/", ":(exclude).")
        if (git("status", "--porcelain", "--untracked-files=no", *others) != "") return null
        return git("rev-parse", "HEAD")
    }

    /** The first line of a manifest names the build. */
    private fun buildOf(manifest: File) = manifest.useLines { it.first() }
}

/** Earlier versions could write the hash of nothing if they could not read their own code. */
internal fun checkPlugin(manifest: File) {
    val isUnknown = manifest.useLines { all ->
        all.any { it.startsWith("V\t") && it.contains("\tplugin $NOTHING") }
    }
    if (isUnknown)
        throw GradleException(
            "Overdub: this build does not know with which version of Overdub it was made, so " +
                "every update of it would be refused. Build it again with --rerun-tasks before " +
                "you ship it."
        )
}

/** How the SHA-256 of no bytes starts. */
private const val NOTHING = "e3b0c44298fc1c14"
