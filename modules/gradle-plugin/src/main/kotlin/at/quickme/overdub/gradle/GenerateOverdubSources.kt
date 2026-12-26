package at.quickme.overdub.gradle

import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/**
 * Writes the host object and the inline templates, so that an app does not have to contain them.
 */
@CacheableTask
abstract class GenerateOverdubSources : DefaultTask() {
    @get:Input abstract val templates: ListProperty<String>

    @get:Input abstract val version: org.gradle.api.provider.Property<String>

    /** The last part of the package, see [AppModules.packageOf]. Empty if this starts the app. */
    @get:Input abstract val module: org.gradle.api.provider.Property<String>

    /** The public key of `overdub dev`. Not there if nothing in the build has hot reload. */
    @get:Input @get:Optional abstract val devServer: org.gradle.api.provider.Property<String>

    @get:OutputDirectory abstract val output: DirectoryProperty

    @get:Inject abstract val files: FileSystemOperations

    @TaskAction
    fun generate() {
        files.delete { delete(output) }
        val dir = output.get().asFile.apply { mkdirs() }
        val texts = "Resources.kt" in templates.get()
        val module = module.get()
        val host =
            if (module.isEmpty()) appHost()
            else
                HOST.replace("package $APP", "package $APP.$module")
                    .replace("object OverdubApp", "object OverdubModule")
        if (module.isNotEmpty())
            dir.resolve("OverdubApp.kt").writeText(HINT.replace("<module>", module))
        dir.resolve(if (module.isEmpty()) "OverdubApp.kt" else "OverdubModule.kt")
            .writeText(
                if (texts) host.replace("\n}\n", TEXTS.replace(TEMPLATES, templatesOf(module)))
                else host
            )
        for (name in templates.get()) dir.resolve(name).writeText(template(name, module))
    }

    private fun appHost(): String {
        val key = devServer.orNull ?: return HOST
        return HOST.replace(
            "OverdubHost() {\n",
            "OverdubHost() {\n    override val devServer: String get() = \"$key\"\n",
        )
    }

    internal companion object {
        private const val APP = "at.quickme.overdub.app"
        private const val TEMPLATES = "at.quickme.overdub.templates"

        fun hostName(module: String) =
            if (module.isEmpty()) "$APP.OverdubApp" else "$APP.$module.OverdubModule"

        /** Two modules must not have classes with the same name. */
        private fun templatesOf(module: String) =
            if (module.isEmpty()) TEMPLATES else "$TEMPLATES.$module"

        fun template(name: String, module: String) =
            resource("templates/$name")
                .replace("package $TEMPLATES", "package ${templatesOf(module)}")

        /** Without it, the message would only be that there is no `OverdubApp`. */
        private val HINT =
            """
            @file:JvmName("Overdub_<module>")

            package at.quickme.overdub.app

            import kotlin.jvm.JvmName

            @Deprecated(
                "Only the module that starts the app has it: the one with overdub { release = \"…\" }",
                level = DeprecationLevel.ERROR,
            )
            internal typealias OverdubApp = at.quickme.overdub.app.<module>.OverdubModule

            """
                .trimIndent()
        private val HOST =
            """
            package at.quickme.overdub.app

            import at.quickme.overdub.OverdubHost

            /** The Overdub compiler plugin fills this in: direct calls to everything a patch may use. */
            public object OverdubApp : OverdubHost() {
                override val hostId: String get() = ""
                override val inventory: String get() = ""
                override val nFns: Int get() = 0
                override val part: String get() = ""
                override val uses: List<OverdubHost> get() = emptyList()
                override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
                override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
            }

            """
                .trimIndent()

        private const val TEXTS =
            """
    override val takesTexts: Boolean get() = true
    override fun text(path: String, offset: Long, size: Long, record: ByteArray): Unit =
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
