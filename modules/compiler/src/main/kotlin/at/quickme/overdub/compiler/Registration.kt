@file:OptIn(ExperimentalCompilerApi::class, MessageCollectorAccess::class)

package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.host.LibrarySurface
import at.quickme.overdub.compiler.host.SurfaceExtension
import at.quickme.overdub.compiler.parts.Compiled
import at.quickme.overdub.compiler.parts.Exports
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.PartFile
import at.quickme.overdub.compiler.parts.TypeTokens
import java.io.File
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.config.jvmClasspathRoots
import org.jetbrains.kotlin.compiler.plugin.AbstractCliOption
import org.jetbrains.kotlin.compiler.plugin.CliOption
import org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey
import org.jetbrains.kotlin.config.MessageCollectorAccess

/**
 * The options of one compilation. A Kotlin daemon compiles several targets at the same time, so
 * nothing about a compilation may live in a global variable.
 */
class Options {
    /** Options of `at.quickme.overdub`. */
    val main = HashMap<String, String>()

    /** Options of `at.quickme.overdub.surface`. */
    val surface = HashMap<String, String>()

    /** Library API that the user wants to offer to updates, see [LibraryApi]. */
    val api = ArrayList<String>()

    /** Found by [SurfaceExtension] before Compose runs, used by [OverdubExtension] after it. */
    val found = LibrarySurface()

    /** Only for the JVM and Android. */
    internal var typeTokens = TypeTokens(emptyList())
    internal val devSources = at.quickme.overdub.compiler.patch.DevSources()

    /**
     * The other modules that this one uses and that updates can change: the manifests of their
     * store builds, or for an update what they contribute to it. A line can also have the modules
     * without the plugin that use this one, and `compileOnly`.
     *
     * A line with `classes` at its end is such a module itself, see [Compiled].
     */
    internal val modules: List<Part> by lazy {
        val list = main["modules"] ?: surface["modules"]
        val (compiled, parts) =
            list
                ?.let { File(it).readLines() }
                .orEmpty()
                .filter { it.isNotEmpty() }
                .map { it.split('\t') }
                .partition { it.getOrNull(2) == "classes" }
        val libraries = compiled.map { Compiled(it[1], File(it[0])) }
        val all = parts.map { columns ->
            val file = File(columns[0])
            val part =
                if (PartFile.isOne(file)) PartFile.read(file)
                else Manifest(file.readLines()).let { Part(it, Exports.of(it.lines)) }
            part.users = columns.getOrElse(1) { "" }.split(',').filter { it.isNotEmpty() }
            part.isCompileOnly = columns.getOrNull(2) == "compileOnly"
            part
        }
        // Only an update has to know, and only if there is something new for them.
        val changed = all.filter { it.isChanged }
        if (changed.isNotEmpty() && libraries.isNotEmpty()) {
            val above = HashMap<String, Set<String>>()
            // two modules can have a class with the same name
            for (part in all) for ((name, supers) in part.above) above.merge(
                name,
                supers,
                Set<String>::plus,
            )
            for (part in changed) part.users =
                (part.users + libraries.filter { it.uses(part, above) }.map { it.name }).distinct()
        }
        all.sortedBy { it.exports.name }
    }

    val absentPackages: Set<String>
        get() =
            (main["absent"] ?: surface["absent"])?.let { File(it).readLines().toSet() }.orEmpty()

    internal companion object {
        private val KEY = CompilerConfigurationKey<Options>("overdub options")

        fun of(configuration: CompilerConfiguration): Options =
            configuration.get(KEY) ?: Options().also { configuration.put(KEY, it) }

        fun ofOrNull(configuration: CompilerConfiguration): Options? = configuration.get(KEY)
    }
}

class OverdubCommandLineProcessor : CommandLineProcessor {
    override val pluginId = PLUGIN_ID
    override val pluginOptions =
        listOf(
                option("mode", "host, patch, dev or force"),
                option("version", "of Overdub, so that an update build can find this plugin again"),
                option("described", "folder with what two plugins wrote about the new source"),
                option("initial", "JVM class build comparison directory"),
                option("comparison", "JVM dev comparison state directory"),
                option("subset", "compare a subset of the sources"),
                option("refreshed", "file that remembers what hot reload has made again"),
                option("clr", "1 for the dotkt CLR backend"),
                option("host", "name of the host object"),
                option("manifest", "file the store build writes and an update build reads"),
                option("out", "the update"),
                option("label", "name of the update"),
                option("report", "text file that lists what the update contains"),
                option("refused", "text file for the reasons why the change cannot be an update"),
                option(
                    "contents",
                    "file that lists what else is in the app, for the ID of a build",
                ),
                option("keep", "regular expression for what always stays native"),
                option("universal", "application and target for universal updates"),
                option("full", "1 puts the whole module into the update"),
                option("resources", "directories with the files that Compose has prepared"),
                option("absent", "file with the packages that the finished app may not contain"),
                option("part", "name of this module, if another one starts the app"),
                option("modules", "file that lists the data of the other modules, see Options"),
            )
            // only for tests and measurements
            .plus(listOf("names", "also", "cls", "repl").map { option(it, "for tests") })

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        Options.of(configuration).main[option.optionName] = value
    }

    internal companion object {
        const val PLUGIN_ID = "at.quickme.overdub"
    }
}

class OverdubCompilerPluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId = OverdubCommandLineProcessor.PLUGIN_ID
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val options = Options.ofOrNull(configuration) ?: return
        options.typeTokens = TypeTokens(configuration.jvmClasspathRoots)
        val log =
            configuration.get(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY)
                ?: MessageCollector.NONE
        IrGenerationExtension.registerExtension(OverdubExtension(options, log))
    }
}

/** A plugin ID of its own, because it has to run before Compose. See [SurfaceExtension]. */
class SurfaceCommandLineProcessor : CommandLineProcessor {
    override val pluginId = PLUGIN_ID
    override val pluginOptions =
        listOf(
            option("host", "name of the host object"),
            CliOption(
                optionName = "api",
                valueDescription = "<package or package/Name>",
                description = "more library API for updates",
                required = false,
                allowMultipleOccurrences = true,
            ),
            option("defaults", "off leaves out the library API that every store build offers"),
            option("libraries", "off leaves out the packages that the app uses"),
            option("absent", "file with the packages that the finished app may not contain"),
            option("modules", "file that lists the data of the other modules, see Options"),
        )

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        val options = Options.of(configuration)
        if (option.optionName == "api") options.api.add(value)
        else options.surface[option.optionName] = value
    }

    internal companion object {
        const val PLUGIN_ID = "at.quickme.overdub.surface"
    }
}

class SurfaceCompilerPluginRegistrar : CompilerPluginRegistrar() {
    override val pluginId = SurfaceCommandLineProcessor.PLUGIN_ID
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val options = Options.ofOrNull(configuration) ?: return
        // An update can only use what the store build has recorded in its manifest.
        if ("comparison" in options.main || "initial" in options.main)
            IrGenerationExtension.registerExtension(options.devSources)
        if (options.surface.isEmpty() || options.main["mode"] in listOf("patch", "dev")) return
        IrGenerationExtension.registerExtension(SurfaceExtension(options))
    }
}

private fun option(name: String, description: String) =
    CliOption(name, "<value>", description, required = false)
