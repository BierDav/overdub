@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.codegen.loc
import java.io.File
import java.util.zip.ZipFile
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.org.objectweb.asm.*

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
        return known.getOrPut(name) { asksInSource(c) || code(name)?.let(::asksInCode) == true }
    }

    /**
     * Both are necessary: the class of an object, and its superclass but not that of `X::class`.
     */
    private fun asksInSource(c: IrClass): Boolean {
        var hasClass = false
        var hasSuperclass = false
        val visitor =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitGetClass(expression: IrGetClass) {
                    hasClass = true
                    super.visitGetClass(expression)
                }

                override fun visitCall(expression: IrCall) {
                    when (expression.symbol.owner.name.asString()) {
                        "<get-javaClass>",
                        "getClass" -> hasClass = true
                        SUPERCLASS ->
                            if (expression.arguments.firstOrNull()?.isNamedClass() != true)
                                hasSuperclass = true
                    }
                    super.visitCall(expression)
                }
            }
        c.acceptChildrenVoid(visitor)
        return hasClass && hasSuperclass
    }

    /** `String::class.java` */
    private fun IrExpression.isNamedClass(): Boolean =
        this is IrClassReference || this is IrCall && arguments.any { it?.isNamedClass() == true }

    private fun asksInCode(code: ByteArray): Boolean {
        // most classes do not even have the name
        if (SUPERCLASS !in code.toString(Charsets.ISO_8859_1)) return false
        var hasClass = false
        var hasSuperclass = false
        val method =
            object : MethodVisitor(Opcodes.ASM9) {
                private var isNamed = false

                override fun visitLdcInsn(value: Any) {
                    isNamed = value is Type
                }

                override fun visitMethodInsn(
                    opcode: Int,
                    owner: String,
                    name: String,
                    descriptor: String,
                    isInterface: Boolean,
                ) {
                    if (name == "getClass") hasClass = true
                    if (name == SUPERCLASS && !isNamed) hasSuperclass = true
                    isNamed = false
                }

                override fun visitVarInsn(opcode: Int, index: Int) {
                    isNamed = false
                }
            }
        val visitor =
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<String>?,
                ) = method
            }
        ClassReader(code).accept(visitor, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return hasClass && hasSuperclass
    }

    private fun code(name: String): ByteArray? = classpath.firstNotNullOfOrNull { root ->
        val path = "$name.class"
        when {
            root.isDirectory -> File(root, path).takeIf { it.isFile }?.readBytes()
            root.isFile ->
                ZipFile(root).use { jar ->
                    jar.getEntry(path)?.let { e -> jar.getInputStream(e).use { it.readBytes() } }
                }
            else -> null
        }
    }

    private companion object {
        const val SUPERCLASS = "getGenericSuperclass"
    }
}
