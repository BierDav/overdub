package at.quickme.overdub.compiler

import at.quickme.overdub.op.Op
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.util.jar.JarFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler

/** Runs the Kotlin compiler with the plugin inside the test process. */
internal object Compiler {
    val PLUGIN: String = System.getProperty("overdub.plugin")

    /**
     * Another version of the plugin. None of its hashes is like one of ours, because it computes
     * them in another way. With `-Poverdub.otherPlugin=released` it is a version that is out.
     */
    val OTHER_PLUGIN: String by lazy {
        if (isReleased) released("overdub-compiler") else withOtherHashes()
    }

    /** A JAR of the version that is out, see `unpackReleased` in the build script. */
    fun released(name: String): String =
        File(System.getProperty("overdub.released"), "$name.jar").path

    private fun withOtherHashes(): String {
        val other = File.createTempFile("overdub-other", ".jar").also { it.deleteOnExit() }
        var changed = 0
        JarFile(PLUGIN).use { jar ->
            ZipOutputStream(other.outputStream().buffered()).use { out ->
                for (entry in jar.entries()) {
                    out.putNextEntry(ZipEntry(entry.name))
                    val content =
                        jar.getInputStream(entry).readBytes().toString(Charsets.ISO_8859_1)
                    val isHash = entry.name.endsWith("/codegen/ModelKt.class")
                    if (isHash) changed += content.split("SHA-256").size - 1
                    val new = if (isHash) content.replace("SHA-256", "SHA-224") else content
                    out.write(new.toByteArray(Charsets.ISO_8859_1))
                }
            }
        }
        check(changed == 1) { "the hash function is somewhere else now" }
        return other.path
    }

    /** The published plugin lacks support for saving enum entries. The rehashed plugin has it. */
    val isReleased = System.getProperty("overdub.otherPlugin") == "released"

    /** Lets another plugin make all store builds. Every update has to be the same as without. */
    val hasOtherPlugin: Boolean = System.getProperty("overdub.otherPlugin", "false") != "false"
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
        libraries: List<File> = LIBRARIES,
    ): Result {
        val classpath = (modules + libraries).joinToString(File.pathSeparator) { it.path }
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
        val out = PrintStream(messages)
        if ("-Xplugin=$PLUGIN" in all || arguments.isEmpty()) {
            val exit = K2JVMCompiler().exec(out, *all.toTypedArray())
            return Result(exit == ExitCode.OK, messages.toString())
        }
        val exit = execute.invoke(alone, out, all.toTypedArray())
        return Result("$exit" == ExitCode.OK.name, messages.toString())
    }

    /**
     * A compiler that does not see the classes of this plugin. In the test process they would come
     * before those of [OTHER_PLUGIN], and both plugins would be the same one.
     *
     * It has [OTHER_PLUGIN] itself. Otherwise the compiler loads the plugin anew for each build, so
     * that the JVM never gets to run it fast.
     */
    private val alone: Any by lazy {
        val own = File(System.getProperty("overdub.classes")).canonicalPath + File.separator
        val libraries =
            System.getProperty("java.class.path").split(File.pathSeparator).map(::File).filter {
                it.canonicalPath != File(PLUGIN).canonicalPath && !it.canonicalPath.startsWith(own)
            }
        val loader =
            URLClassLoader(
                (libraries + File(OTHER_PLUGIN) + OnlyManifest.JAR)
                    .map { it.toURI().toURL() }
                    .toTypedArray(),
                ClassLoader.getPlatformClassLoader(),
            )
        loader.loadClass(K2JVMCompiler::class.java.name).getConstructor().newInstance()
    }
    private val execute by lazy {
        alone.javaClass.getMethod("exec", PrintStream::class.java, Array<String>::class.java)
    }

    /** The arguments that turn the plugin on, in the order that the Gradle plugin uses, too. */
    fun overdubArguments(
        options: List<Pair<String, String>>,
        surfaceOptions: List<Pair<String, String>>,
        plugin: String = PLUGIN,
    ): List<String> =
        listOf(
            "-Xplugin=$plugin",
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

    /** The test classpath may have the runtime as classes or as a jar. */
    val runtime by lazy {
        val name = "at/quickme/overdub/Overdub.class"
        LIBRARIES.single { library ->
            if (library.isDirectory) File(library, name).exists()
            else JarFile(library).use { it.getEntry(name) != null }
        }
    }

    fun librariesWith(runtime: File) = LIBRARIES.map { if (it == this.runtime) runtime else it }

    fun classLoader(classes: File, libraries: List<File> = LIBRARIES) =
        URLClassLoader(
            (listOf(classes) + libraries).map { it.toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        )

    /**
     * Loads and installs an update inside of the app that [loader] has loaded.
     *
     * @return what the update says about the saved state, see [Op.SAVES]
     */
    fun install(loader: ClassLoader, patch: ByteArray, hostName: String): String? {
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
        fun get(name: String) = module.javaClass.getMethod("get$name").invoke(module)
        return if (get("Live") as Int and Op.SAVES == 0) null
        else (get("Strs") as Array<*>).last() as String
    }
}
