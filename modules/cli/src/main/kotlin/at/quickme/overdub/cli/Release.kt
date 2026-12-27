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
        val gradle =
            startGradle(project.toFile().canonicalFile, listOf("overdubRelease", "--console=plain"))
        gradle.outputStream.close()
        // Include warnings for every target this computer could not build.
        gradle.inputStream.bufferedReader().forEachLine { echo(it) }
        val exit = gradle.waitFor()
        if (exit != 0) throw ProgramResult(exit)
    }
}
