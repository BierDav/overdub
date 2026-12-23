package at.quickme.overdub.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

/** Unpacks the list of library API that comes with the plugin. */
@CacheableTask
abstract class WriteOverdubSurface : DefaultTask() {
    @get:Input abstract val version: Property<String>

    @get:OutputFile abstract val output: RegularFileProperty

    @TaskAction
    fun write() =
        output.get().asFile.writeText(GenerateOverdubSources.resource("surface/default.txt"))
}
