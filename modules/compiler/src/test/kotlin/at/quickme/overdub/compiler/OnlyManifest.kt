@file:OptIn(ExperimentalCompilerApi::class)

package at.quickme.overdub.compiler

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment

/**
 * A compiler plugin for a build of which only the manifest counts. It runs after Overdub and leaves
 * nothing for the rest of the compiler, which takes most of the time. Not for the plugin of a
 * release: `overdub update` makes a complete build with it, and that could fail.
 */
class OnlyManifest : CompilerPluginRegistrar() {
    override val pluginId = ID
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) =
        IrGenerationExtension.registerExtension(Clear)

    private object Clear : IrGenerationExtension {
        override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
            for (f in moduleFragment.files) f.declarations.clear()
        }
    }

    internal companion object {
        private const val ID = "at.quickme.overdub.manifest"

        /** The compiler takes plugins only as a JAR. */
        val JAR: File by lazy {
            val jar = File.createTempFile("overdub-manifest", ".jar").also { it.deleteOnExit() }
            val name = OnlyManifest::class.java.name
            ZipOutputStream(jar.outputStream()).use { out ->
                out.putNextEntry(
                    ZipEntry("META-INF/services/${CompilerPluginRegistrar::class.java.name}")
                )
                out.write(name.toByteArray())
                for (type in
                    listOf(OnlyManifest::class.java, Clear::class.java, Companion::class.java)) {
                    val path = type.name.replace('.', '/') + ".class"
                    out.putNextEntry(ZipEntry(path))
                    out.write(type.classLoader.getResourceAsStream(path)!!.readBytes())
                }
            }
            jar
        }

        /** Last, because the others still need the code. */
        val ARGUMENTS
            get() = listOf("-Xplugin=$JAR", "-Xcompiler-plugin-order=at.quickme.overdub>$ID")
    }
}
