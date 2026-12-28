package at.quickme.overdub.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.work.DisableCachingByDefault

/** Only an explicit desktop preparation may publish a main class for a development scene. */
@DisableCachingByDefault(because = "Records absolute locations in this checkout")
abstract class PrepareScene : DefaultTask() {
    @get:Input abstract val entry: Property<String>
    @get:Classpath abstract val runtime: ConfigurableFileCollection
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val manifest: RegularFileProperty
    @get:OutputFile abstract val descriptor: RegularFileProperty

    @TaskAction
    fun write() {
        val header = manifest.get().asFile.useLines { it.first() }
        val paths = runtime.files.filter { it.exists() }.map { it.absolutePath }
        require(paths.none { it.contains('\n') || it.contains('\r') })
        descriptor.get().asFile.writeText((listOf(header, entry.get()) + paths).joinToString("\n"))
    }
}
