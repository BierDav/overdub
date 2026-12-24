package at.quickme.overdub.gradle

import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/**
 * Writes the host object and the inline templates, so that an app does not have to contain them.
 */
@CacheableTask
abstract class GenerateOverdubSources : DefaultTask() {
    @get:Input abstract val templates: ListProperty<String>

    @get:Input abstract val version: org.gradle.api.provider.Property<String>

    @get:OutputDirectory abstract val output: DirectoryProperty

    @get:Inject abstract val files: FileSystemOperations

    @TaskAction
    fun generate() {
        files.delete { delete(output) }
        val dir = output.get().asFile.apply { mkdirs() }
        val texts = "Resources.kt" in templates.get()
        dir.resolve("OverdubApp.kt").writeText(if (texts) HOST.replace("\n}\n", TEXTS) else HOST)
        for (name in templates.get()) dir.resolve(name).writeText(resource("templates/$name"))
    }

    internal companion object {
        const val HOST_NAME = "at.quickme.overdub.app.OverdubApp"
        private val HOST =
            """
            package at.quickme.overdub.app

            import at.quickme.overdub.OverdubHost

            /** The Overdub compiler plugin fills this in: direct calls to everything a patch may use. */
            object OverdubApp : OverdubHost() {
                override val hostId: String get() = ""
                override val nFns: Int get() = 0
                override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
                override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
            }

            """
                .trimIndent()

        private const val TEXTS =
            """
    override fun text(path: String, offset: Long, size: Long, record: ByteArray) =
        at.quickme.overdub.templates.keepText(path, offset, size, record)
}
"""

        fun resource(path: String): String =
            checkNotNull(GenerateOverdubSources::class.java.classLoader.getResource(path)) {
                    "$path is missing in the plugin"
                }
                .readText()
    }
}
