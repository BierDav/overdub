package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Path

internal class Release : CliktCommand(name = "release") {
    override fun help(context: Context) =
        "Keeps the manifests of the store build. Commit the overdub directory of each app."

    private val project by
        option(help = "folder of the Gradle project")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))

    override fun run() {
        val root = project.toFile().canonicalFile
        val gradle = startGradle(root, listOf("overdubRelease", "--console=plain"))
        gradle.outputStream.close()
        val kept = mutableSetOf<String>()
        // Include warnings for every target this computer could not build.
        gradle.inputStream.bufferedReader().forEachLine {
            echo(it)
            if (it.startsWith("Overdub: keep ")) kept += it
        }
        val exit = gradle.waitFor()
        if (exit != 0) throw ProgramResult(exit)
        // KeepRelease names the folders it wrote. Never guess from an older release.
        if (kept.isEmpty()) return
        for ((dir, keys) in ReleaseKeys(root).recorded) {
            if ("Overdub: keep $dir in Git, updates of ${dir.name} need it" !in kept) continue
            val name = dir.relativeTo(root)
            if (keys.isEmpty())
                echo("$name recorded no public keys. Check how the app gets them before uploading.")
            else
                echo(
                    "$name trusts ${keys.joinToString()}. Run `overdub key check` before uploading."
                )
        }
    }
}
