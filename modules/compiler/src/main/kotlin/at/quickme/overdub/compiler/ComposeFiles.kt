@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.host.ResourceCalls
import java.io.File
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrStringConcatenation
import org.jetbrains.kotlin.ir.types.isString
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * The images, fonts, texts and other files that Compose has prepared for the app.
 *
 * @param directories what the Gradle plugin of Compose writes for every source set of the target,
 *   separated like a class path
 */
internal class ComposeFiles(directories: String?, m: IrModuleFragment) {
    /**
     * Where the finished app has the files of this module, such as
     * `composeResources/app.generated.resources/`. Only the class `Res` knows it.
     */
    val root: String = rootOf(m)

    private val files: Map<String, List<File>> =
        directories
            .orEmpty()
            .split(File.pathSeparator)
            .filter { it.isNotEmpty() }
            .map(::File)
            .flatMap { d ->
                d.walk()
                    .onFail { _, e -> throw e }
                    .filter { it.isFile }
                    .map { root + it.relativeTo(d).invariantSeparatorsPath to it }
            }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()

    /** Their content by their path in the finished app. */
    val hashes: Map<String, String> = files.mapValues { (_, f) ->
        f.joinToString("+") { sha(it.readBytes()) }
    }

    /** Null if it is not there, or in several source sets, as only Gradle knows which one wins. */
    fun file(path: String): File? = files[path]?.singleOrNull()

    /** How the source code calls it: `drawable/icon.png`. */
    fun label(path: String): String = path.removePrefix(root)

    /** From the code `suspend fun readBytes(path: String) = readResourceBytes("<root>" + path)`. */
    private fun rootOf(m: IrModuleFragment): String {
        var root = ""
        val find =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitCall(expression: IrCall) {
                    if (expression.symbol.owner.isOfCompose("readResourceBytes"))
                        expression.arguments[0]
                            ?.known()
                            ?.takeIf { !it.isWhole && it.end.isEmpty() && it.start.endsWith('/') }
                            ?.let { root = it.start }
                    super.visitCall(expression)
                }
            }
        for (f in m.files) for (c in f.declarations) if (c is IrClass && c.kind == ClassKind.OBJECT)
            c.functions.filter { it.name.asString() == "readBytes" }.forEach { it.acceptVoid(find) }
        return root
    }
}

/** A function in the resource library of Compose. */
internal fun IrFunction.isOfCompose(name: String): Boolean =
    this.name.asString() == name &&
        (parent as? IrPackageFragment)?.packageFqName?.asString() == ResourceCalls.COMPOSE_RESOURCES

/** The number of the parameter with this name, -1 if there is none. */
internal fun IrConstructorCall.index(name: String): Int =
    symbol.owner.parameters.indexOfFirst { it.name.asString() == name }

/** The value that this always passes for the parameter with this name, null if there is none. */
internal fun IrConstructorCall.value(name: String): Any? = valueOf(arguments.getOrNull(index(name)))

/** What the compiler can say about a text that the app puts together while it runs. */
internal class KnownText(val start: String, val end: String, val isWhole: Boolean) {
    operator fun plus(next: KnownText) =
        KnownText(
            if (isWhole) start + next.start else start,
            if (next.isWhole) end + next.end else next.end,
            isWhole && next.isWhole,
        )

    fun canBe(text: String): Boolean =
        if (isWhole) text == start
        else
            text.length >= start.length + end.length && text.startsWith(start) && text.endsWith(end)

    companion object {
        val NOTHING = KnownText("", "", isWhole = false)
    }
}

internal fun IrExpression.known(): KnownText {
    (valueOf(this) as? String)?.let {
        return KnownText(it, it, isWhole = true)
    }
    val parts =
        when {
            this is IrStringConcatenation -> arguments
            this is IrCall && symbol.owner.name.asString() == "plus" && type.isString() -> arguments
            else -> return KnownText.NOTHING
        }
    return parts.map { it?.known() ?: KnownText.NOTHING }.reduce(KnownText::plus)
}

/** The value that this always has, null if it can be another one. */
internal fun valueOf(e: IrExpression?): Any? =
    when (e) {
        is IrConst -> e.value
        is IrStringConcatenation -> e.arguments.map { valueOf(it) ?: return null }.joinToString("")
        is IrGetField -> valueOf(e.symbol.owner.initializer?.expression)
        is IrCall ->
            e.symbol.owner.correspondingPropertySymbol
                ?.owner
                ?.takeIf { it.isConst }
                ?.let { valueOf(it.backingField?.initializer?.expression) }
        else -> null
    }
