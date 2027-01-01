package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.Extended
import at.quickme.overdub.compiler.codegen.SavedState
import at.quickme.overdub.compiler.codegen.isAny
import at.quickme.overdub.compiler.codegen.isThrowable
import at.quickme.overdub.compiler.codegen.loc
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * What the JVM cannot do with the classes of an update. Nobody knows whether the app does it, so
 * these are notes and no refusals.
 *
 * @param ofUpdate the classes that exist only in the update, also those that replace one
 * @param isSaved whether Java can serialize the entries of an enum of the update, see [SavedState]
 */
internal class NotInUpdate(
    private val ofUpdate: Set<IrClass>,
    private val extended: Map<IrClass, Extended>,
    private val isAndroid: Boolean,
    private val isSaved: (IrClass) -> Boolean,
) {
    /** @param own the declared classes of the module */
    fun notes(own: Collection<IrClass>, files: Collection<IrFile>): List<String> =
        own.mapNotNull(::serialization) +
            own.filter { it.isEnumClass && it in ofUpdate && isSaved(it) }
                .map {
                    "${loc(it)}: The update changes ${it.name}. Java serialization of its entries " +
                        "in files or Intent extras may fail across versions. Save the entry name instead"
                } +
            own.filter { isAndroid && it.isLost() }.map(::saving) +
            files.flatMap(::javaClasses)

    /**
     * [SavedState] refuses what it sees, but not a function of the app such as `fun <T> keep(x:
     * T)`.
     */
    private fun saving(c: IrClass) =
        "${loc(c)}: Android cannot keep an entry of ${c.name}, which the update adds or changes. " +
            "If one gets into rememberSaveable, a SavedStateHandle or a Bundle where the build " +
            "does not see it, such as through a function with a type parameter, the app crashes"

    /** Exceptions and entries of enums always have the interface, and hardly anybody uses it. */
    private fun serialization(c: IrClass): String? {
        val isObject = c.kind == ClassKind.CLASS || c.kind == ClassKind.OBJECT
        if (!isObject || c.isThrowable()) return null
        val isParcelable = c.isBelow("android.os.Parcelable")
        if (!isParcelable && !c.isBelow("java.io.Serializable")) return null
        val name = c.name.asString()
        val kind = if (isParcelable) "Parcelable" else "Serializable"
        val end =
            if (isParcelable) "Android cannot keep it in a Bundle, and the app would crash"
            else
                "Java serialization of it, for example in a Bundle, throws a NotSerializableException"
        if (c in ofUpdate || extended[c]?.added?.isNotEmpty() == true)
            return "${loc(c)}: $name is $kind, and the update adds or changes it. $end"
        val enum =
            c.properties
                .mapNotNull { it.backingField?.type }
                .firstNotNullOfOrNull { t ->
                    t.classes().firstOrNull { it.isEnumClass && it in ofUpdate }
                } ?: return null
        val risk =
            if (isSaved(enum))
                "Java serialization across versions may fail. Save the entry name instead"
            else end
        return "${loc(c)}: $name is $kind and holds entries of ${enum.name}, which the update changes. $risk"
    }

    private fun IrClass.isLost() = isEnumClass && this in ofUpdate && !isSaved(this)

    private fun IrClass.isBelow(name: String) =
        getAllSuperclasses().any { it.kotlinFqName.asString() == name }

    private fun IrType.classes(): List<IrClass> =
        listOfNotNull(classOrNull?.owner) +
            (this as? IrSimpleType)?.arguments.orEmpty().flatMap {
                it.typeOrNull?.classes().orEmpty()
            }

    /** The classes that an object of this type is below. */
    private fun IrType.bounds(): List<IrClass> =
        when (val c = classifierOrNull) {
            is IrClassSymbol -> listOf(c.owner)
            is IrTypeParameterSymbol -> c.owner.superTypes.flatMap { it.bounds() }
            else -> emptyList()
        }

    /** A value of the type `Any` could be everything. That would be a note for each logger. */
    private fun javaClasses(file: IrFile): List<String> {
        val found = LinkedHashSet<String>()
        file.acceptChildrenVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitCall(expression: IrCall) {
                    super.visitCall(expression)
                    val throws =
                        when (expression.symbol.owner.kotlinFqName.asString()) {
                            "kotlin.jvm.<get-java>",
                            "kotlin.jvm.<get-javaObjectType>" -> true
                            "kotlin.jvm.<get-javaClass>" -> false
                            else -> return
                        }
                    val of = expression.arguments.firstOrNull()
                    val value = if (throws) (of as? IrGetClass)?.argument else of
                    val types = value?.type?.bounds().orEmpty().filterNot { it.isAny() }
                    if (types.isEmpty() || types.any { it in ofUpdate }) return
                    val sub =
                        ofUpdate
                            .filter { c -> types.all(c::isSubclassOf) }
                            .minByOrNull { it.kotlinFqName.asString() } ?: return
                    val line = file.fileEntry.getLineNumber(expression.startOffset) + 1
                    val what =
                        if (throws) "::class.java throws a ClassCastException"
                        else "javaClass is a class of Overdub"
                    found +=
                        "${file.fileEntry.name.substringAfterLast('/')}:$line: for an object of ${sub.name}, which is in the update, $what"
                }
            }
        )
        return found.toList()
    }
}
