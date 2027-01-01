@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.codegen.loc
import java.io.File
import java.util.zip.ZipFile
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.Opcodes
import org.jetbrains.org.objectweb.asm.Type
import org.jetbrains.org.objectweb.asm.tree.*
import org.jetbrains.org.objectweb.asm.tree.analysis.*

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

    private fun asksInSource(c: IrClass): Boolean {
        val asked = Asked()
        val visitor =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitCall(expression: IrCall) {
                    val f = expression.symbol.owner
                    val own = expression.arguments.map { isClassOf(c, it) }
                    if (f.name.asString() == SUPERCLASS) asked.superclassOf(own.firstOrNull())
                    else if (f.name.asString() != "<get-java>")
                        for ((p, isOwn) in f.parameters.zip(own)) if (
                            isOwn == true &&
                                p.kind != IrParameterKind.DispatchReceiver &&
                                p.type.canLookAtClass()
                        )
                            asked.isPassedOn = true
                    super.visitCall(expression)
                }
            }
        c.acceptChildrenVoid(visitor)
        return asked.result
    }

    /** Not `Any`, as in `"$javaClass"`. A type parameter is that of `let` and the like. */
    private fun IrType.canLookAtClass() =
        classifierOrNull is IrTypeParameterSymbol || classFqName?.asString() in CLASSES

    /** Is [x] the class of the `this` in [c]? Null if that is not to see here. */
    private fun isClassOf(c: IrClass, x: IrExpression?): Boolean? =
        when (x) {
            is IrClassReference -> false
            is IrGetClass -> isThis(c, x.argument)
            is IrGetValue ->
                (x.symbol.owner as? IrVariable)
                    ?.takeIf { !it.isVar }
                    ?.let { isClassOf(c, it.initializer) }
            is IrCall ->
                when (x.symbol.owner.name.asString()) {
                    "<get-javaClass>",
                    "getClass" -> isThis(c, x.arguments.firstOrNull())
                    "<get-java>",
                    "getSuperclass" -> isClassOf(c, x.arguments.firstOrNull())
                    else -> null
                }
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
        val c = ClassNode()
        ClassReader(code).accept(c, ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        for (m in c.methods) Analyzer(Classes(c.name, asked)).analyze(c.name, m)
        return asked.result
    }

    /**
     * Which class somebody asks for its superclass. That of another object or `String::class` does
     * not matter. A parameter or a field can have any, so this only counts if the class of `this`
     * goes to another function.
     */
    private class Asked {
        var isPassedOn = false
        private var isOwn = false
        private var isUnknown = false

        /** @param own whether it is the class of `this`, null if nobody knows */
        fun superclassOf(own: Boolean?) {
            if (own == null) isUnknown = true else isOwn = isOwn || own
        }

        val result
            get() = isOwn || isUnknown && isPassedOn
    }

    /** Follows `this` and its class through the variables of a method in [owner]. */
    private class Classes(private val owner: String, private val asked: Asked) :
        BasicInterpreter(Opcodes.ASM9) {
        private class Known(type: Type, val isOwn: Boolean, val isClass: Boolean) :
            BasicValue(type) {
            override fun equals(other: Any?) =
                other is Known && other.isOwn == isOwn && other.isClass == isClass

            override fun hashCode() = 2 * isOwn.hashCode() + isClass.hashCode()
        }

        private fun known(isOwn: Boolean, isClass: Boolean) =
            Known(Type.getObjectType("java/lang/Object"), isOwn, isClass)

        // a lambda gets `this` as its first parameter
        override fun newParameterValue(isInstance: Boolean, local: Int, type: Type): BasicValue =
            if (local == 0 && type.descriptor == "L$owner;") known(isOwn = true, isClass = false)
            else super.newParameterValue(isInstance, local, type)

        override fun newOperation(insn: AbstractInsnNode): BasicValue? =
            if (insn is LdcInsnNode && insn.cst is Type) known(isOwn = false, isClass = true)
            else super.newOperation(insn)

        override fun copyOperation(insn: AbstractInsnNode, value: BasicValue) = value

        override fun unaryOperation(insn: AbstractInsnNode, value: BasicValue): BasicValue? =
            if (insn.opcode == Opcodes.CHECKCAST && value is Known) value
            else super.unaryOperation(insn, value)

        override fun naryOperation(
            insn: AbstractInsnNode,
            values: List<BasicValue>,
        ): BasicValue? {
            val first = values.firstOrNull() as? Known
            val ofClass = first?.takeIf { it.isClass }
            val call = insn as? MethodInsnNode
            when {
                call?.name == "getClass" && values.size == 1 ->
                    return known(first != null && first.isOwn && !first.isClass, isClass = true)
                call?.name == "getSuperclass" && ofClass != null -> return ofClass
                call?.name == SUPERCLASS -> asked.superclassOf(ofClass?.isOwn)
                call != null && call.owner != "java/lang/Class" -> {
                    val types = Type.getArgumentTypes(call.desc).map { it.className }
                    for ((value, type) in values.takeLast(types.size).zip(types)) if (
                        value is Known && value.isOwn && value.isClass && type in CLASSES
                    )
                        asked.isPassedOn = true
                }
            }
            return super.naryOperation(insn, values)
        }

        override fun merge(value1: BasicValue, value2: BasicValue): BasicValue =
            when {
                value1 == value2 -> value1
                value1 is Known && value1.isOwn && value1.isClass -> value1
                value2 is Known && value2.isOwn && value2.isClass -> value2
                value1 is Known || value2 is Known ->
                    BasicValue.REFERENCE_VALUE.takeIf { value1.isReference && value2.isReference }
                        ?: BasicValue.UNINITIALIZED_VALUE
                else -> super.merge(value1, value2)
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

        /** What a function takes that looks at a class. */
        val CLASSES = setOf("java.lang.Class", "java.lang.reflect.Type", "kotlin.reflect.KClass")
    }
}
