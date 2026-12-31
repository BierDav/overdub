package at.quickme.overdub.gradle

import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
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

    /** What `overdub { }` says about updates. Only for the module that starts the app. */
    @get:Input abstract val publicKeys: ListProperty<String>

    @get:Input @get:Optional abstract val server: org.gradle.api.provider.Property<String>

    /** The manifests of the app that an update is for. None in a normal build. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val installed: ConfigurableFileCollection

    @get:OutputDirectory abstract val output: DirectoryProperty

    @get:Inject abstract val files: FileSystemOperations

    @TaskAction
    fun generate() {
        files.delete { delete(output) }
        val dir = output.get().asFile.apply { mkdirs() }
        val texts = "Resources.kt" in templates.get()
        val module = module.get()
        val app = module.isEmpty()
        if (!app) dir.resolve("OverdubApp.kt").writeText(HINT.replace("<module>", module))
        val name = if (app) "OverdubApp" else "OverdubModule"
        val body = buildString {
            append(
                HOST.replace("package $APP", if (app) "package $APP" else "package $APP.$module")
                    .replace("object OverdubApp", "object $name")
            )
            if (app) {
                devServer.orNull?.let {
                    appendLine("    override val devServer: String get() = \"$it\"")
                }
                val keys = publicKeys.get().also(PublicKeys::check)
                // An update for an app that has some must not say that there are none.
                val isUnknown = keys.isEmpty() && !installed.isEmpty
                if (canAsk()) append(keysOf(null)) else if (!isUnknown) append(keysOf(keys))
                append(
                    START.replace(
                        "<server>",
                        server.orNull?.also(::checkServer)?.let(::quoted) ?: "null",
                    )
                )
                if ("Compose.kt" in templates.get()) append(EFFECT)
            }
            if (texts) append(TEXTS.replace(TEMPLATES, templatesOf(module)))
            appendLine("}")
            // The compiler skips host members. Keep the actual calls visible to its entry discovery
            // so that a changed caller can still reach them from the interpreter.
            if (app) {
                append(START_BODY)
                if ("Compose.kt" in templates.get()) append(EFFECT_BODY)
            }
        }
        dir.resolve("$name.kt").writeText(body)
        for (name in templates.get()) dir.resolve(name).writeText(template(name, module))
    }

    /** Not if the store build is from 0.1.0-beta.10 or before. */
    private fun canAsk(): Boolean {
        val all = installed.files
        return all.isNotEmpty() && all.all { file -> file.useLines { l -> l.any { KEYS in it } } }
    }

    internal companion object {
        /** The function in [START_BODY], as it is in a manifest. */
        private const val KEYS = "keysOfInstalledApp("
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
            @file:OptIn(at.quickme.overdub.OverdubCompilerApi::class)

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
            """
                .trimIndent() + "\n"

        /**
         * The values of the build file are in members of the host, which no update replaces: they
         * belong to the app in the store. But an update has its own version of a member that it
         * calls, so that one asks the installed app.
         *
         * @param keys null in such an update
         */
        private fun keysOf(keys: List<String>?): String {
            val value =
                keys?.joinToString(prefix = "listOf(", postfix = ")") { quoted(it) }
                    ?: "keysOfInstalledApp(this)"
            return "\n    override val publicKeys: List<String> get() = $value\n"
        }

        private fun quoted(text: String) =
            "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""

        private const val START =
            """
    /**
     * Installs the current update, and then asks the server for the next one in the background. Call
     * it before anything else in the app. Only the first call in a process does something. All
     * processes of an app can call it. A desktop app that only hands a link to the window that is
     * already open does that before, as such a start would count as one that did not work.
     *
     * @param directory where the app may keep files that stay, such as `noBackupFilesDir.path` on
     *   Android and Application Support on iOS
     * @param publicKeys from `overdub keygen`, see `publicKeys` in the build file. Without any, the
     *   app takes no updates.
     * @param server an https address, see `server` in the build file
     * @param groups who may get an update before others, such as `staff`
     * @param checkNow false to only call `Updates.check()` yourself
     * @param onEvent gets everything that happens to updates, on any thread. By default it is
     *   printed.
     * @throws IllegalArgumentException if a key is not one of `overdub keygen`. The build checks
     *   those in the build file.
     */
    public fun start(
        directory: String,
        publicKeys: List<String> = this.publicKeys,
        server: String? = <server>,
        groups: Set<String> = emptySet(),
        checkNow: Boolean = true,
        onEvent: (at.quickme.overdub.UpdateEvent) -> Unit = ::println,
    ): Unit = startUpdates(directory, publicKeys, server, groups, checkNow, onEvent)
"""

        /** An update can only call what the app has an entry for, also if the app never did. */
        private const val START_BODY =
            """
/** In an update, the host is still the one of the installed app. */
@Suppress("unused")
private fun keysOfInstalledApp(host: OverdubHost): List<String> = host.publicKeys

private fun startUpdates(
    directory: String,
    publicKeys: List<String>,
    server: String?,
    groups: Set<String>,
    checkNow: Boolean,
    onEvent: (at.quickme.overdub.UpdateEvent) -> Unit,
) {
    at.quickme.overdub.Updates.start(OverdubApp, directory, publicKeys, server, groups, checkNow, onEvent)
}

@Suppress("unused")
private suspend fun forLaterUpdates(): List<Any?> {
    val updates = at.quickme.overdub.Updates
    updates.uiStarted()
    updates.confirm()
    updates.signal("")
    val event = updates.check(emptySet())
    return listOf(
        updates.check(),
        updates.accept(ByteArray(0)),
        updates.running,
        updates.describeCrash(Exception()),
        event.kind,
        event.message,
        event.update,
        at.quickme.overdub.UpdateEvent.Kind.READY,
        at.quickme.overdub.UpdateEvent.Kind.UP_TO_DATE,
        at.quickme.overdub.UpdateEvent.Kind.OFFLINE,
        at.quickme.overdub.UpdateEvent.Kind.REFUSED,
        at.quickme.overdub.UpdateEvent.Kind.WENT_BACK,
        at.quickme.overdub.UpdateEvent.Kind.STORAGE,
        at.quickme.overdub.UpdateEvent.Kind.WARNING,
    )
}
"""

        private const val EFFECT =
            """
    /**
     * Tells that an update works once the UI has been there for five seconds. Put it at the
     * beginning of the root of the UI, so that a UI that hangs while it is drawn is noticed, too.
     */
    @androidx.compose.runtime.Composable
    public fun UpdateEffect(): Unit = ConfirmStartup()
"""

        private const val EFFECT_BODY =
            """
@androidx.compose.runtime.Composable
private fun ConfirmStartup() {
    // At once and not in an effect, which would only run after the whole UI was drawn.
    at.quickme.overdub.Updates.uiStarted()
    androidx.compose.runtime.LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(5000L)
        at.quickme.overdub.Updates.confirm()
    }
}
"""

        private const val TEXTS =
            """
    override val takesTexts: Boolean get() = true
    override fun text(path: String, offset: Long, size: Long, record: ByteArray): Unit =
        at.quickme.overdub.templates.keepText(path, offset, size, record)
"""

        fun resource(path: String): String =
            checkNotNull(GenerateOverdubSources::class.java.classLoader.getResource(path)) {
                    "$path is missing in the plugin"
                }
                .readText()
    }
}
