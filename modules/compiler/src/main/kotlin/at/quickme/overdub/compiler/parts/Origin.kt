@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import org.jetbrains.kotlin.descriptors.SourceElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.library.metadata.KlibDeserializedContainerSource
import org.jetbrains.kotlin.library.uniqueName
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinaryClass
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinarySourceElement

/**
 * Where the compiler has found a declaration that is not in the source of this module.
 *
 * @param place the JAR, the folder or the klib, null if the compiler does not say it
 * @param name for something outside of classes: the class of its file on the JVM, or the name of
 *   the klib on Native. Together with the package this is the same in every module.
 */
internal class Origin(val place: String?, val name: String)

/** The declaration in the file or package that contains this one, or is this one. */
internal fun IrDeclaration.outermost(): IrDeclaration {
    var d = this
    while (true) d = d.parent as? IrDeclaration ?: return d
}

/** Null for what the compiler makes itself, such as `arrayOf`, and for Java. */
internal fun origin(outermost: IrDeclaration): Origin? =
    when (val source = source(outermost)) {
        is KotlinJvmBinarySourceElement -> Origin(place(source.binaryClass), "")
        is JvmPackagePartSource -> {
            val file = source.facadeClassName ?: source.className
            val name = file.fqNameForTopLevelClassMaybeWithDollars.asString()
            // the standard library has a few files in another package than their functions
            val home = (outermost.parent as IrPackageFragment).packageFqName.asString() + "."
            Origin(source.knownJvmBinaryClass?.let(::place), name.removePrefix(home))
        }
        is KlibDeserializedContainerSource ->
            Origin(source.klib.canonicalPath.toString(), source.klib.uniqueName)
        else -> null
    }

private fun source(d: IrDeclaration): SourceElement? {
    if (d is IrClass) return d.source
    val property =
        when (d) {
            is IrSimpleFunction -> d.correspondingPropertySymbol?.owner
            is IrField -> d.correspondingPropertySymbol?.owner
            else -> null
        }
    return (d as? IrMemberWithContainerSource)?.containerSource ?: property?.containerSource
}

/** The JAR or folder is what is left of the location without the name of the class. */
private fun place(c: KotlinJvmBinaryClass): String? {
    val inside = c.classId.asString().replace('.', '$') + ".class"
    return c.location.replace('\\', '/').takeIf { it.endsWith(inside) }?.removeSuffix(inside)
}
