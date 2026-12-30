package at.quickme.overdub.gradle

import java.io.File
import java.lang.ref.SoftReference
import java.net.URLClassLoader
import java.security.MessageDigest
import org.gradle.api.Action
import org.gradle.api.DefaultTask
import org.gradle.api.Task
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFile
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.*
import org.gradle.work.DisableCachingByDefault
import org.jetbrains.kotlin.compilerRunner.ArgumentUtils
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerArgumentsProducer
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

/** Keep Kotlin's actual arguments, including fragments, compiler plugins and their order. */
@OptIn(org.jetbrains.kotlin.gradle.InternalKotlinGradlePluginApi::class)
internal class DevArguments(private val file: Provider<RegularFile>) : Action<Task> {
    override fun execute(task: Task) {
        val compile = task as KotlinCompile
        val args =
            compile.createCompilerArguments(
                KotlinCompilerArgumentsProducer.CreateCompilerArgumentsContext.default
            )
        val out = file.get().asFile
        out.parentFile.mkdirs()
        out.outputStream().buffered().use { stream ->
            java.io.DataOutputStream(stream).use { data ->
                for (arg in ArgumentUtils.convertArgumentsToStringList(args)) {
                    val bytes = arg.encodeToByteArray()
                    data.writeInt(bytes.size)
                    data.write(bytes)
                }
            }
        }
    }
}

/**
 * The JVM compile task owns the classes, including Kotlin's incremental state. This task owns the
 * comparison and the link. A new part can need only the link, with no Kotlin sources dirty.
 */
@DisableCachingByDefault(because = "uses local compiler paths and the last comparison")
abstract class DevCompare : DefaultTask() {
    @get:Classpath abstract val compiler: ConfigurableFileCollection
    @get:InputFile abstract val arguments: RegularFileProperty
    @get:InputFiles abstract val sources: ConfigurableFileCollection
    @get:OutputDirectory abstract val output: DirectoryProperty
    @get:LocalState abstract val cache: DirectoryProperty

    @TaskAction
    fun compare() {
        val loader = compilerLoader(compiler.files)
        val thread = Thread.currentThread()
        val old = thread.contextClassLoader
        try {
            thread.contextClassLoader = loader
            val type = loader.loadClass("at.quickme.overdub.compiler.patch.DevCompiler")
            val method =
                type.getMethod(
                    "compare",
                    File::class.java,
                    File::class.java,
                    File::class.java,
                    Boolean::class.javaPrimitiveType,
                )
            val error =
                method.invoke(
                    null,
                    arguments.get().asFile,
                    output.get().asFile,
                    cache.get().asFile,
                    logger.isInfoEnabled,
                ) as String?
            if (error != null) throw org.gradle.api.GradleException(error)
        } finally {
            thread.contextClassLoader = old
        }
    }

    /** Keep the compiler classes warm across saves. No project, task or compilation lives here. */
    private companion object {
        private var previous: Pair<String, SoftReference<URLClassLoader>>? = null

        @Synchronized
        fun compilerLoader(files: Set<File>): URLClassLoader {
            val digest = MessageDigest.getInstance("SHA-256")
            for (file in files) {
                digest.update(file.path.toByteArray())
                file.inputStream().use { input ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                }
            }
            val key = digest.digest().toHexString()
            previous
                ?.takeIf { it.first == key }
                ?.second
                ?.get()
                ?.let {
                    return it
                }
            val urls = files.map { it.toURI().toURL() }.toTypedArray()
            return URLClassLoader(urls, ClassLoader.getPlatformClassLoader()).also {
                previous = key to SoftReference(it)
            }
        }
    }
}
