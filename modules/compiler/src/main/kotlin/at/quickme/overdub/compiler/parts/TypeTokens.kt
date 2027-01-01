@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.codegen.loc
import java.io.File
import java.util.zip.ZipFile
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * Finds classes that ask the class of an object what stands in the `<…>` of its superclass, such as
 * `object : TypeToken<List<Song>>() {}` of Gson or a `TypeReference` of Jackson. An object that an
 * update makes cannot answer that, because its class is one of the installed app for all such
 * objects.
 *
 * @param classpath the folders and JAR files that the module is compiled against
 */
internal class TypeTokens(private val classpath: List<File>) {
    private val known = HashMap<String, Boolean>()

    /** What to say if the update makes an object of [c], null if nobody asks. */
    fun problem(c: IrClass): String? {
        var above = above(c)
        while (above != null && above.typeParameters.isNotEmpty() && !asks(above)) above =
            above(above)
        if (above == null || above.typeParameters.isEmpty()) return null
        return "${loc(c)}: ${above.name} looks for the type in its <…> with reflection, and an " +
            "object that the update makes does not have it. Keep this object in a function or " +
            "val that the update does not change, or name the type in another way, such as " +
            "TypeToken.getParameterized of Gson"
    }

    private fun above(c: IrClass): IrClass? =
        c.superTypes.mapNotNull { it.classOrNull?.owner }.firstOrNull { it.kind == ClassKind.CLASS }

    private fun asks(c: IrClass): Boolean {
        val name = c.classId?.asString()?.replace('.', '$') ?: return asksInSource(c)
        return known.getOrPut(name) { asksInSource(c) || code(name)?.contains(QUESTION) == true }
    }

    private fun asksInSource(c: IrClass): Boolean {
        var asks = false
        val visitor =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitCall(expression: IrCall) {
                    if (expression.symbol.owner.name.asString() == QUESTION) asks = true
                    super.visitCall(expression)
                }
            }
        c.acceptChildrenVoid(visitor)
        return asks
    }

    /** The names of everything that a class calls are in its file as they are. */
    private fun code(name: String): String? =
        classpath
            .firstNotNullOfOrNull { root ->
                val path = "$name.class"
                when {
                    root.isDirectory -> File(root, path).takeIf { it.isFile }?.readBytes()
                    root.isFile ->
                        ZipFile(root).use { jar ->
                            jar.getEntry(path)?.let { e ->
                                jar.getInputStream(e).use { it.readBytes() }
                            }
                        }
                    else -> null
                }
            }
            ?.toString(Charsets.ISO_8859_1)

    private companion object {
        const val QUESTION = "getGenericSuperclass"
    }
}
