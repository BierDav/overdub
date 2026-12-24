@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.ComposeFiles
import at.quickme.overdub.compiler.KnownText
import at.quickme.overdub.compiler.Res
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.host.ResourceCalls
import at.quickme.overdub.compiler.host.ResourceCalls.Companion.isReader
import at.quickme.overdub.compiler.isOfCompose
import at.quickme.overdub.compiler.known
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrVariable
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrContainerExpression
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.expressions.IrGetField
import org.jetbrains.kotlin.ir.expressions.IrGetValue
import org.jetbrains.kotlin.ir.expressions.IrReturn
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.isAny
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.util.allOverridden
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.parentClassOrNull
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * Finds the code of the app that would go past an update and still use a file of the installed app.
 *
 * @param accessors the generated ones, such as `Res.drawable.icon`
 */
internal class ResourceUses(
    private val m: IrModuleFragment,
    private val prepared: ComposeFiles,
    private val accessors: Set<IrProperty>,
) {
    /** `Res.getUri` for a [path]. */
    private inner class Address(val path: KnownText, val place: String) {
        fun leadsTo(file: String): Boolean {
            if (path.canBe(file)) return true
            // a page can have its pictures and styles anywhere, `../css/style.css`
            if (path.end.substringAfterLast('.', "").lowercase() in ALONE) return false
            return file.startsWith("${prepared.root}files/") ||
                file.startsWith(path.start.substring(0, path.start.lastIndexOf('/') + 1))
        }
    }

    /**
     * An image or a font in the hands of a function that reads it without asking the update.
     *
     * @property accessors which ones it can be, null if nobody can tell
     */
    private class Gift(
        val type: String,
        val accessors: Set<IrProperty>?,
        val to: String,
        val place: String,
    )

    private val addresses = ArrayList<Address>()
    private val gifts = ArrayList<Gift>()
    private var ownReader: String? = null

    /** Functions of the app that only pass a path on, like `Res.getUri`, and what they add. */
    private val passing = HashMap<IrFunction, KnownText>()

    init {
        for (f in m.files) if (!isGlue(f)) f.acceptVoid(Passing())
        for (f in m.files) if (!isGlue(f)) f.acceptVoid(Uses(f))
    }

    fun problems(changed: Map<String, PatchFile>, carried: List<Res>): List<String> {
        val result = LinkedHashSet<String>()
        fun refuse(all: Collection<PatchFile>, place: String, reason: String) {
            for ((isRemoved, files) in all.groupBy { it.isRemoved }) {
                val names =
                    files.take(NAMES).joinToString { it.label } +
                        if (files.size > NAMES) " and ${files.size - NAMES} more" else ""
                val what = if (isRemoved) "was removed" else "changed or is new"
                result += "file $names $what, but $place $reason. ${Resources.WAY_OUT}"
            }
        }
        ownReader?.let {
            refuse(changed.values, it, "uses a ResourceReader itself, which does not know updates")
        }
        for (a in addresses) {
            val files = changed.values.filter { a.leadsTo(it.path) }
            if (files.isNotEmpty())
                refuse(
                    files,
                    a.place,
                    "asks for an address with getUri, and whoever opens that, such as a player or " +
                        "a web view, only finds the file of the installed app. Read it with " +
                        "Res.readBytes",
                )
        }
        val byName = changed.values.associateBy { it.name }
        for (g in gifts) {
            val files =
                carried
                    .filter { g.accessors?.contains(it.p) ?: it.isA(g.type) }
                    .flatMap { r -> r.paths().mapNotNull { changed[it] ?: byName[it] } }
                    .distinct()
            if (files.isNotEmpty())
                refuse(
                    files,
                    g.place,
                    "gives it to ${g.to}, which is not in this module and reads only the files " +
                        "of the installed app",
                )
        }
        return result.toList()
    }

    private fun Res.isA(type: String) =
        type == RESOURCE || p.getter?.returnType?.classFqName?.asString() == type

    /** The generated class `Res` is the app's own code, too, but the library of Compose is not. */
    private fun isGlue(f: IrFile) =
        f.packageFqName.asString().let {
            it == "at.quickme.overdub.templates" || it == ResourceCalls.COMPOSE_RESOURCES
        }

    private fun isLibrary(f: IrFunction) =
        f.outerFile().let { it == null || it.module !== m || isGlue(it) }

    private open class Everything : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
    }

    /** `fun getUri(path: String) = getResourceUri("composeResources/app/" + path)` */
    private inner class Passing : Everything() {
        override fun visitFunction(declaration: IrFunction) {
            val path = declaration.parameters.lastOrNull()
            declaration.body?.acceptVoid(
                object : Everything() {
                    override fun visitCall(expression: IrCall) {
                        val text = expression.arguments.lastOrNull()?.known()
                        if (
                            expression.symbol.owner.isOfCompose("getResourceUri") &&
                                text?.start == prepared.root &&
                                path != null &&
                                declaration.name.asString() == "getUri"
                        )
                            passing[declaration] = KnownText(text.start, text.start, isWhole = true)
                        super.visitCall(expression)
                    }
                }
            )
            super.visitFunction(declaration)
        }
    }

    private inner class Uses(private val file: IrFile) : Everything() {
        private fun at(e: IrElement): String =
            file.fileEntry.name.substringAfterLast('/') +
                if (e.startOffset < 0) "" else ":${file.fileEntry.getLineNumber(e.startOffset) + 1}"

        override fun visitFunction(declaration: IrFunction) {
            if (declaration in passing) return
            if (declaration is IrSimpleFunction) offer(declaration)
            super.visitFunction(declaration)
        }

        /** `override val icon get() = Res.drawable.icon`, and a library calls it. */
        private fun offer(f: IrSimpleFunction) {
            // A class can also inherit it, from another class of the app or from the library.
            val code = f.real()
            if (isLibrary(code) || code.body == null) return
            f.allOverridden()
                .firstOrNull { !it.isFakeOverride && isLibrary(it) }
                ?.let { offer(code, it, if (f.isFakeOverride) f.parentClassOrNull ?: f else f) }
        }

        private fun offer(f: IrSimpleFunction, asked: IrSimpleFunction, place: IrElement) {
            val type = f.returnType.resource() ?: return
            if (isLibrary(asked) && !cannotRead(asked))
                gifts += Gift(type, f.returned(), nameOf(asked), at(place))
        }

        /** `Source { Res.drawable.icon }`, where `Source` is an interface of a library. */
        override fun visitTypeOperator(expression: IrTypeOperatorCall) {
            val lambda = (expression.argument as? IrFunctionExpression)?.function
            if (expression.operator == IrTypeOperator.SAM_CONVERSION && lambda != null)
                expression.typeOperand.classOrNull
                    ?.owner
                    ?.functions
                    ?.singleOrNull { it.modality == Modality.ABSTRACT }
                    ?.let { offer(lambda, it.real(), expression) }
            super.visitTypeOperator(expression)
        }

        override fun visitClass(declaration: IrClass) {
            if (declaration.isReaderClass()) ownReader = at(declaration)
            super.visitClass(declaration)
        }

        override fun visitFunctionReference(expression: IrFunctionReference) {
            val f = expression.symbol.owner
            if (f in passing || f.isOfCompose("getResourceUri"))
                addresses += Address(KnownText.NOTHING, at(expression))
            super.visitFunctionReference(expression)
        }

        override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
            val f = expression.symbol.owner
            val before = passing[f]
            val path = expression.arguments.lastOrNull()
            when {
                before != null ->
                    addresses +=
                        Address(before + (path?.known() ?: KnownText.NOTHING), at(expression))
                f.isOfCompose("getResourceUri") ->
                    addresses += Address(path?.known() ?: KnownText.NOTHING, at(expression))
                f.isOfCompose("<get-LocalResourceReader>") ||
                    f.parentClassOrNull?.isReaderClass() == true -> ownReader = at(expression)
                isLibrary(f) && !f.isReader() && !isOwnMember(f) -> gift(f, expression)
            }
            super.visitFunctionAccess(expression)
        }

        private fun gift(f: IrFunction, e: IrFunctionAccessExpression) {
            for ((p, a) in f.parameters.zip(e.arguments)) {
                // the library has a value of its own, and that is no image of this app
                if (a == null) continue
                val type = p.type.resource()
                if (type != null) gifts += Gift(type, a.accessors(), nameOf(f), at(e))
                // some libraries take an image as `Any`
                else if (p.type.makeNotNull().isAny() && !cannotRead(f))
                    for (one in a.results()) one?.type?.resource()?.let {
                        gifts += Gift(it, one.accessors(), nameOf(f), at(e))
                    }
            }
        }
    }

    /** `icon.hashCode()`, which every data class with an image calls. */
    private fun isOwnMember(f: IrFunction) = f.parentClassOrNull?.kotlinFqName?.asString() in TYPES

    /** A function of a library that does not know the resources of Compose. */
    private fun cannotRead(f: IrFunction): Boolean {
        val name = f.getPackageFragment().packageFqName.asString() + "."
        return !name.startsWith("${ResourceCalls.COMPOSE_RESOURCES}.") &&
            OTHERS.any { name.startsWith(it) }
    }

    private fun nameOf(f: IrFunction): String {
        val of = f.parentClassOrNull?.kotlinFqName ?: f.getPackageFragment().packageFqName
        val property = (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
        return "${of.asString()}.${(property?.name ?: f.name).asString()}"
    }

    /** What a function returns, see [Gift.accessors]. */
    private fun IrSimpleFunction.returned(): Set<IrProperty>? {
        val all = ArrayList<Set<IrProperty>?>()
        body?.acceptVoid(
            object : Everything() {
                override fun visitReturn(expression: IrReturn) {
                    if (expression.returnTargetSymbol == symbol) all += expression.value.accessors()
                    super.visitReturn(expression)
                }
            }
        )
        return all.union()
    }

    /** Null if one of them is, or if there is none. */
    private fun List<Set<IrProperty>?>.union(): Set<IrProperty>? =
        if (isEmpty() || any { it == null }) null else filterNotNull().flatten().toSet()

    /**
     * Everything that an expression can be: `url ?: Res.drawable.icon` is one of two. Null stands
     * for what nobody can tell.
     */
    private fun IrExpression.results(): List<IrExpression?> =
        when (this) {
            is IrWhen -> branches.flatMap { it.result.results() }
            is IrTry -> tryResult.results() + catches.flatMap { it.result.results() }
            is IrContainerExpression ->
                (statements.lastOrNull() as? IrExpression)?.results() ?: listOf(null)
            // Compose puts a `when` with composable conditions into a variable.
            is IrGetValue ->
                (symbol.owner as? IrVariable)?.takeIf { !it.isVar }?.initializer?.results()
                    ?: listOf(this)
            is IrTypeOperatorCall -> {
                val inner = if (operator in CASTS) argument.results() else listOf(this)
                // after `if (model is DrawableResource)` only the cast knows what it is
                val isLost =
                    type.resource() != null &&
                        inner.any { it?.type?.resource() == null && !it.isNothing() }
                if (isLost) listOf(this) else inner
            }
            else -> listOf(this)
        }

    /** `null`, or something like `error("…")` that never gives a value. */
    private fun IrExpression?.isNothing() =
        this is IrConst && value == null || this != null && type.isNothing()

    private fun IrExpression.accessors(): Set<IrProperty>? =
        results()
            .map { one ->
                when {
                    one.isNothing() -> emptySet()
                    one is IrCall ->
                        one.symbol.owner.correspondingPropertySymbol
                            ?.owner
                            ?.takeIf { it in accessors }
                            ?.let(::setOf)
                    one is IrGetField ->
                        one.symbol.owner.takeIf { it.isFinal }?.initializer?.expression?.accessors()
                    else -> null
                }
            }
            .union()

    /** The kind of image or font in this type, also as a type argument, null if there is none. */
    private fun IrType.resource(): String? =
        classFqName?.asString()?.takeIf { it in TYPES }
            ?: (this as? IrSimpleType)?.arguments?.firstNotNullOfOrNull {
                it.typeOrNull?.resource()
            }

    private fun IrClass.isReaderClass(): Boolean =
        kotlinFqName.asString() == "${ResourceCalls.COMPOSE_RESOURCES}.ResourceReader" ||
            superTypes.any { it.classOrNull?.owner?.isReaderClass() == true }

    private companion object {
        /** How many files a message names. */
        const val NAMES = 3
        const val RESOURCE = "${ResourceCalls.COMPOSE_RESOURCES}.Resource"
        val TYPES =
            setOf(
                RESOURCE,
                "${ResourceCalls.COMPOSE_RESOURCES}.DrawableResource",
                "${ResourceCalls.COMPOSE_RESOURCES}.FontResource",
            )

        /** Where the libraries come from that cannot show an image of Compose resources. */
        val OTHERS =
            listOf("android", "androidx", "java", "javax", "kotlin", "kotlinx", "org.jetbrains")
                .map { "$it." }

        val CASTS =
            setOf(
                IrTypeOperator.CAST,
                IrTypeOperator.IMPLICIT_CAST,
                IrTypeOperator.IMPLICIT_NOTNULL,
                IrTypeOperator.SAFE_CAST,
            )

        /**
         * Types of files that never point to other files. An SVG could, but whoever shows it as an
         * image does not load them: neither image libraries do, nor a browser for `<img>`.
         */
        val ALONE =
            ("aac aiff avif bin bmp caf csv db flac gif heic ico jpeg jpg json lottie m4a m4v mkv " +
                    "mov mp3 mp4 oga ogg ogv opus otf pdf png riv srt svg ttf txt vtt wav webm " +
                    "webp woff woff2 zip")
                .split(' ')
                .toSet()
    }
}
