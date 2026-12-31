package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.ModuleState
import java.io.File
import java.util.zip.ZipFile
import org.jetbrains.org.objectweb.asm.ClassReader

/**
 * A module without the plugin as the app has it, only for the JVM and Android.
 *
 * Gradle knows which modules it brings into the app, but not which ones it was only compiled
 * against (`compileOnly`). Its classes say that.
 *
 * @param classes a folder or a JAR file
 */
internal class Compiled(val name: String, private val classes: File) {
    /** The full names of all classes that its code uses. */
    private val used: Set<String> by lazy {
        val all = HashSet<String>()
        if (classes.isDirectory)
            for (file in classes.walk().onFail { _, e -> throw e }) if (file.extension == "class")
                read(file.readBytes(), all)
        if (classes.isFile && classes.extension == "jar")
            ZipFile(classes).use { jar ->
                for (entry in jar.entries()) if (entry.name.endsWith(".class"))
                    read(jar.getInputStream(entry).use { it.readBytes() }, all)
            }
        all
    }

    private fun read(code: ByteArray, all: MutableSet<String>) {
        val reader = ClassReader(code)
        val buffer = CharArray(reader.maxStringLength)
        for (i in 1 until reader.itemCount) {
            val at = reader.getItem(i)
            // the entry behind a long number is empty
            if (at > 0 && reader.readByte(at - 1) == CLASS)
                reader.readUTF8(at, buffer)?.let { all.add(it.replace('/', '.').replace('$', '.')) }
        }
    }

    /**
     * @param above for every class of the modules with the plugin, the names of all above it. A
     *   call of something that a class inherits only names that class.
     */
    fun uses(p: Part, above: Map<String, Set<String>>): Boolean {
        val names = p.content.keys.mapNotNullTo(HashSet(), ModuleState::classIn)
        return used.any { it in names || above[it].orEmpty().any(names::contains) }
    }

    private companion object {
        /** Marks the name of a class among the constants of a class file. */
        const val CLASS = 7
    }
}
