package at.quickme.overdub.compiler

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

/** Runs the Kotlin compiler with the plugin inside the test process. */
internal object Compiler {
    private val PLUGIN: String = System.getProperty("overdub.plugin")
    val TEMPLATES: String = System.getProperty("overdub.templates")
    private val CLASSPATH: String = System.getProperty("overdub.classpath")
    private val COMPOSE_PLUGIN: String =
        CLASSPATH.split(File.pathSeparator).single { "kotlin-compose-compiler-plugin" in it }
    private val SERIALIZATION_PLUGIN: String =
        CLASSPATH.split(File.pathSeparator).single { "kotlin-serialization-compiler-plugin" in it }
    /** What the small apps are made with. */
    val LIBRARIES: List<File> = CLASSPATH.split(File.pathSeparator).map(::File)

    init {
        // Like a Kotlin daemon: keep what the compiler knows about the JARs for the next
        // compilation.
        System.setProperty("kotlin.environment.keepalive", "true")
    }

    /** Whether it compiled, and the messages of the compiler. */
    data class Result(val success: Boolean, val messages: String)

    /** @param modules compiled classes of other modules */
    fun compile(
        sources: File,
        out: File,
        arguments: List<String> = emptyList(),
        modules: List<File> = emptyList(),
    ): Result {
        val classpath = (modules.map { it.path } + CLASSPATH).joinToString(File.pathSeparator)
        val common =
            listOf(sources.path, "-d", out.path, "-cp", classpath, "-no-stdlib", "-no-reflect") +
                listOf("-nowarn", "-jvm-target", "17", "-Xplugin=$COMPOSE_PLUGIN") +
                // These programs also look at Overdub from the inside, which apps do not.
                "-opt-in=androidx.compose.runtime.InternalComposeApi,androidx.compose.runtime.ComposeCompilerApi,at.quickme.overdub.OverdubInternalApi"
        // Last, like in an app that applies it after Overdub.
        val serialization =
            if (sources.walk().any { it.isFile && "@Serializable" in it.readText() })
                listOf("-Xplugin=$SERIALIZATION_PLUGIN")
            else emptyList()
        val messages = ByteArrayOutputStream()
        val all = common + arguments + serialization
        val exit = K2JVMCompiler().exec(PrintStream(messages), *all.toTypedArray())
        return Result(exit == ExitCode.OK, messages.toString())
    }

    /** The arguments that turn the plugin on, in the order that the Gradle plugin uses, too. */
    fun overdubArguments(
        options: List<Pair<String, String>>,
        surfaceOptions: List<Pair<String, String>>,
    ): List<String> =
        listOf(
            "-Xplugin=$PLUGIN",
            "-Xcompiler-plugin-order=at.quickme.overdub.surface>androidx.compose.compiler.plugins.kotlin",
            "-Xcompiler-plugin-order=androidx.compose.compiler.plugins.kotlin>at.quickme.overdub",
            "-Xcompiler-plugin-order=at.quickme.overdub.surface>at.quickme.overdub",
            "-Xcompiler-plugin-order=org.jetbrains.kotlinx.serialization>at.quickme.overdub",
        ) +
            pluginOptions("at.quickme.overdub", options) +
            pluginOptions("at.quickme.overdub.surface", surfaceOptions)

    private fun pluginOptions(plugin: String, options: List<Pair<String, String>>) =
        options.flatMap { (name, value) ->
            listOf("-P", "plugin:$plugin:$name=$value")
        }

    fun classLoader(classes: File, libraries: List<File> = LIBRARIES) =
        URLClassLoader(
            (listOf(classes) + libraries).map { it.toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        )

    /** Loads and installs an update inside of the app that [loader] has loaded. */
    fun install(loader: ClassLoader, patch: ByteArray, hostName: String) {
        val host = loader.loadClass(hostName).getField("INSTANCE").get(null)
        val type = loader.loadClass("at.quickme.overdub.Overdub")
        val overdub = type.getField("INSTANCE").get(null)
        val parse =
            type.getMethod(
                "parse",
                ByteArray::class.java,
                loader.loadClass("at.quickme.overdub.OverdubHost"),
            )
        val module = parse.invoke(overdub, patch, host)
        type.getMethod("install", module.javaClass).invoke(overdub, module)
    }
}
