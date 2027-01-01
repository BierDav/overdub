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
     * Which class somebody asks for its superclass. That of another object or `String::class` does
     * not matter. Behind a variable or a parameter it can be any, so then it only counts if the
     * class of `this` is used at all.
     */
    private class Asked {
        var isOwnClassUsed = false
        private var isOwn = false
        private var isUnknown = false

        /** @param own whether it is the class of `this`, null if nobody knows */
        fun superclassOf(own: Boolean?) {
            if (own == null) isUnknown = true else isOwn = isOwn || own
        }

        val result
            get() = isOwn || isUnknown && isOwnClassUsed
    }

    private fun asksInSource(c: IrClass): Boolean {
        val asked = Asked()
        val visitor =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitExpression(expression: IrExpression) {
                    if (isClassOf(c, expression) == true) asked.isOwnClassUsed = true
                    if (expression.isCallOf(SUPERCLASS))
                        asked.superclassOf(isClassOf(c, expression.receiver()))
                    super.visitExpression(expression)
                }
            }
        c.acceptChildrenVoid(visitor)
        return asked.result
    }

    private fun IrExpression.isCallOf(name: String) =
        this is IrCall && symbol.owner.name.asString() == name

    private fun IrExpression.receiver() = (this as IrCall).arguments.firstOrNull()

    /** Is [x] the class of the `this` in [c]? Null if that is not to see here. */
    private fun isClassOf(c: IrClass, x: IrExpression?): Boolean? =
        when {
            x is IrClassReference -> false
            x is IrGetClass -> isThis(c, x.argument)
            x == null -> null
            x.isCallOf("<get-javaClass>") || x.isCallOf("getClass") -> isThis(c, x.receiver())
            x.isCallOf("<get-java>") -> isClassOf(c, x.receiver())
            else -> null
        }

    private fun isThis(c: IrClass, x: IrExpression?): Boolean {
        val value = (x as? IrGetValue)?.symbol?.owner ?: return false
        return value.name.asString() == "<this>" && value.type.classOrNull == c.symbol
    }

    private fun asksInCode(code: ByteArray): Boolean {
        // most classes do not even have the name
        if (SUPERCLASS !in code.toString(Charsets.ISO_8859_1)) return false
        val asked = Asked()
        val reader = ClassReader(code)
        val visitor =
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitMethod(
                    access: Int,
                    name: String,
                    descriptor: String,
                    signature: String?,
                    exceptions: Array<String>?,
                ): MethodVisitor {
                    // a lambda gets `this` as its first parameter
                    val first = Type.getArgumentTypes(descriptor).firstOrNull()?.descriptor
                    val isMember = access and Opcodes.ACC_STATIC == 0
                    return Calls(asked, isMember || first == "L${reader.className};")
                }
            }
        reader.accept(visitor, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return asked.result
    }

    /** Looks at what is directly in front of a call. */
    private class Calls(private val asked: Asked, private val hasThis: Boolean) :
        MethodVisitor(Opcodes.ASM9) {
        private var isThis = false
        private var isOwnClass: Boolean? = null

        private fun reset() {
            isThis = false
            isOwnClass = null
        }

        override fun visitVarInsn(opcode: Int, index: Int) {
            reset()
            isThis = hasThis && opcode == Opcodes.ALOAD && index == 0
        }

        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) =
            reset()

        override fun visitLdcInsn(value: Any) {
            reset()
            if (value is Type) isOwnClass = false
        }

        override fun visitMethodInsn(
            opcode: Int,
            owner: String,
            name: String,
            descriptor: String,
            isInterface: Boolean,
        ) {
            val wasThis = isThis
            val ownClass = isOwnClass
            reset()
            if (name == "getClass") {
                if (wasThis) asked.isOwnClassUsed = true
                isOwnClass = wasThis
            }
            if (name == SUPERCLASS) asked.superclassOf(ownClass)
        }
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
