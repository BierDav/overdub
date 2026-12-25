package at.quickme.overdub.gradle

import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/** Writes the inline template for kotlinx.coroutines if a target uses that library. */
@CacheableTask
abstract class GenerateCoroutines : DefaultTask() {
    @get:Input abstract val hasCoroutines: Property<Boolean>

    @get:Input abstract val module: Property<String>

    @get:Input abstract val version: Property<String>

    @get:OutputDirectory abstract val output: DirectoryProperty

    @get:Inject abstract val files: FileSystemOperations

    @TaskAction
    fun generate() {
        files.delete { delete(output) }
        val dir = output.get().asFile.apply { mkdirs() }
        if (!hasCoroutines.get()) return
        val name = "Coroutines.kt"
        dir.resolve(name).writeText(GenerateOverdubSources.template(name, module.get()))
    }
}
