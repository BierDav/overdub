package at.quickme.overdub.cli

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * Freeze all classpath entries once, before continuous compilation or another build can replace
 * them.
 */
internal class SceneBase
private constructor(private val main: String, private val classpath: String) {
    fun launch(directory: File, fixture: String, host: String): Process {
        require(fixture.matches(Regex("[a-zA-Z0-9._-]{1,64}")))
        val java = File(System.getProperty("java.home"), "bin/java").path
        return ProcessBuilder(
                java,
                "-Djava.awt.headless=true",
                "-Duser.home=${directory.path}",
                "-Djava.io.tmpdir=${directory.path}",
                "-cp",
                classpath,
                main,
                fixture,
                host,
            )
            .directory(directory)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .apply {
                // App configurations and preferences should follow the scene, too.
                for (name in
                    listOf(
                        "HOME",
                        "APPDATA",
                        "LOCALAPPDATA",
                        "XDG_CONFIG_HOME",
                        "XDG_CACHE_HOME",
                        "XDG_DATA_HOME",
                        "TMPDIR",
                        "TEMP",
                        "TMP",
                    )) environment()[name] = directory.path
            }
            .start()
    }

    companion object {
        fun read(app: InstalledApp, host: String, folder: File): SceneBase? {
            if (!app.sceneFile.isFile) return null
            val lines = app.sceneFile.readLines()
            if (lines.firstOrNull() != "H\t$host") return null
            val entry = lines.getOrNull(1) ?: return null
            require(entry.matches(Regex("[a-zA-Z_][a-zA-Z0-9_$.]*")))
            val paths = lines.drop(2)
            require(paths.isNotEmpty())
            val base = Files.createTempDirectory(folder.toPath(), "base").toFile()
            val posix = Files.getFileStore(base.toPath()).supportsFileAttributeView("posix")
            val frozen = paths.mapIndexed { index, path ->
                val from = File(path)
                val to = base.resolve("$index").resolve(from.name)
                require(from.exists() && from.isAbsolute && from.name !in setOf("", ".", ".."))
                for (source in from.walkTopDown()) {
                    require(!Files.isSymbolicLink(source.toPath())) {
                        "Unexpected classpath symlink"
                    }
                    val target = to.resolve(source.relativeTo(from))
                    if (source.isDirectory) target.mkdirs()
                    else {
                        source.copyTo(target)
                        // Windows' read-only attribute also blocks cleanup.
                        if (posix)
                            Files.setPosixFilePermissions(
                                target.toPath(),
                                PosixFilePermissions.fromString("r--------"),
                            )
                    }
                }
                to.path
            }
            return SceneBase(entry, frozen.joinToString(File.pathSeparator))
        }
    }
}
