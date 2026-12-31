@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.ComposeFiles
import at.quickme.overdub.compiler.KnownText
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.host.ResourceCalls
import at.quickme.overdub.compiler.host.ResourceCalls.Companion.isReader
import at.quickme.overdub.compiler.isOfCompose
import at.quickme.overdub.compiler.isTemplate
import at.quickme.overdub.compiler.known
import at.quickme.overdub.compiler.parts.Others
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrField
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrParameterKind
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.declarations.IrTypeParameter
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
import org.jetbrains.kotlin.ir.expressions.IrSetField
import org.jetbrains.kotlin.ir.expressions.IrSetValue
import org.jetbrains.kotlin.ir.expressions.IrSpreadElement
import org.jetbrains.kotlin.ir.expressions.IrTry
import org.jetbrains.kotlin.ir.expressions.IrTypeOperator
import org.jetbrains.kotlin.ir.expressions.IrTypeOperatorCall
import org.jetbrains.kotlin.ir.expressions.IrVararg
import org.jetbrains.kotlin.ir.expressions.IrWhen
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.classifierOrNull
import org.jetbrains.kotlin.ir.types.isAny
import org.jetbrains.kotlin.ir.types.isNothing
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.util.allOverridden
import org.jetbrains.kotlin.ir.util.functions
import org.jetbrains.kotlin.ir.util.getPackageFragment
import org.jetbrains.kotlin.ir.util.isFunctionTypeOrSubtype
import org.jetbrains.kotlin.ir.util.isSuspendFunction
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.parentClassOrNull
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * Finds the code of a module that hands files of Compose to somebody who does not ask the update
 * for them. Whether one of these files has changed is for [FileProblems].
 *
 * @param accessors the generated ones, such as `Res.drawable.icon`
 * @param takesFiles whether the installed module looks into updates when it shows a file
 */
internal class ResourceUses(
    private val m: IrModuleFragment,
    private val prepared: ComposeFiles,
    private val accessors: Set<IrProperty>,
    private val others: Others,
    private val takesFiles: Boolean,
) {
    val found = FileUses()

    /** Functions of the app that only pass a path on, like `Res.getUri`, and what they add. */
    private val passing = HashSet<IrFunction>()

    init {
        for (f in m.files) if (!isGlue(f)) f.acceptVoid(Passing())
        for (f in m.files) if (!isGlue(f)) f.acceptVoid(Uses(f))
    }

    /** The names of the functions that only pass a path on. */
    val addressing: Set<String>
        get() = passing.mapTo(HashSet(), Keys::fn)

    /** The generated class `Res` is the app's own code, too, but the library of Compose is not. */
    private fun isGlue(f: IrFile) =
        f.isTemplate() || f.packageFqName.asString() == ResourceCalls.COMPOSE_RESOURCES

    private fun isLibrary(f: IrFunction) =
        f.outerFile().let {
            if (it == null || it.module !== m) !others.has(f) else isGlue(it)
        }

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
                            passing += declaration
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
            for (p in declaration.parameters) keep(p.defaultValue?.expression, p.type)
            super.visitFunction(declaration)
        }

        /** `override val icon get() = Res.drawable.icon`, and a library calls it. */
        private fun offer(f: IrSimpleFunction) {
            // A class can also inherit it, from another class of the app or from the library.
            val code = f.real()
            val isElsewhere = others.has(code)
            if (isLibrary(code) || code.body == null && !isElsewhere) return
            // The module with that class has looked after what is above it.
            if (isElsewhere && !f.isFakeOverride) return
            // The same is true for what the inherited code overrides itself.
            val known = if (f.isFakeOverride) code.allOverridden().toSet() else emptySet()
            f.allOverridden()
                .firstOrNull { !it.isFakeOverride && isLibrary(it) && it !in known }
                ?.let { offer(code, it, if (f.isFakeOverride) f.parentClassOrNull ?: f else f) }
        }

        private fun offer(f: IrSimpleFunction, asked: IrSimpleFunction, place: IrElement) {
            if (!isLibrary(asked) || cannotRead(asked)) return
            val type = f.returnType.resource()
            if (type != null)
                found.gifts += FileUses.Gift(type, f.returned(), nameOf(asked), at(place))
            else for (x in f.results()) hand(x, f.returnType, nameOf(asked), at(place))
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
            if (declaration.isReaderClass()) found.ownReader = at(declaration)
            super.visitClass(declaration)
        }

        override fun visitFunctionReference(expression: IrFunctionReference) {
            val f = expression.symbol.owner
            if (rootOf(f) != null || f.isOfCompose("getResourceUri"))
                found.addresses += address(KnownText.NOTHING, rootOf(f), expression)
            super.visitFunctionReference(expression)
        }

        override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
            val f = expression.symbol.owner
            val before = rootOf(f)
            val path = expression.arguments.lastOrNull()
            when {
                before != null ->
                    found.addresses +=
                        address(
                            KnownText(before, before, isWhole = true) +
                                (path?.known() ?: KnownText.NOTHING),
                            before,
                            expression,
                        )
                f.isOfCompose("getResourceUri") ->
                    found.addresses += address(path?.known() ?: KnownText.NOTHING, null, expression)
                f.isOfCompose("<get-LocalResourceReader>") ||
                    f.parentClassOrNull?.isReaderClass() == true -> found.ownReader = at(expression)
                isLibrary(f) && !(f.isReader() && takesFiles) && !isOwnMember(f) ->
                    gift(f, expression)
                !isLibrary(f) ->
                    for ((p, a) in f.parameters.zip(expression.arguments)) a?.elements()?.forEach {
                        keep(it, p.varargElementType ?: p.type)
                    }
            }
            if (isLibrary(f) && cannotRead(f)) store(f, expression)
            super.visitFunctionAccess(expression)
        }

        private fun address(path: KnownText, root: String?, e: IrElement) =
            FileUses.Address(path, root ?: prepared.root, at(e))

        /** [value] goes to a place of the type [to]. */
        private fun keep(value: IrExpression?, to: IrType) {
            if (value == null || to.resource() != null) return
            for (one in value.results()) one?.type?.resource()?.let {
                found.lost += it to one.accessors()
            }
        }

        /** The function [to] of a library gets [value] as a [type] and does not ask the update. */
        private fun hand(value: IrExpression, type: IrType, to: String, place: String) {
            for (one in value.elements().flatMap { it.results() }) {
                val image = one?.type?.given()?.resource()
                if (image != null) found.gifts += FileUses.Gift(image, one.accessors(), to, place)
                else if (type.canHoldAnything() && one?.type?.canHoldAnything() != false)
                    found.unknown += to to place
            }
        }

        /**
         * `ArrayList<Any>().add(…)` and `mutableStateOf<Any>(…)`, but not `listOf(…)`, whose type
         * still says what is in it.
         */
        private fun store(f: IrFunction, e: IrFunctionAccessExpression) {
            for ((i, p) in f.parameters.withIndex()) {
                val a = e.arguments[i] ?: continue
                val type = p.varargElementType ?: p.type
                // also `Pair<K, V>` of `mapOf` and `Collection<E>` of `addAll`
                val inside = type.parameters()
                if (inside.isEmpty()) continue
                val receiver =
                    e.arguments.getOrNull(0)?.takeIf {
                        f.parameters[0].kind != IrParameterKind.Regular && it !== a
                    }
                val own = inside.filter { it.parent == f }.map { e.typeArguments[it.index] }
                val isKnown =
                    if (own.isNotEmpty() && own.all { it?.resource() == null }) false
                    else receiver == null || receiver.type.resource() != null
                if (!isKnown && (e.type.resource() == null || receiver == null))
                    a.elements().forEach { keep(it, type) }
            }
        }

        override fun visitVariable(declaration: IrVariable) {
            keep(declaration.initializer, declaration.type)
            super.visitVariable(declaration)
        }

        override fun visitField(declaration: IrField) {
            keep(declaration.initializer?.expression, declaration.type)
            super.visitField(declaration)
        }

        override fun visitSetValue(expression: IrSetValue) {
            keep(expression.value, expression.symbol.owner.type)
            super.visitSetValue(expression)
        }

        override fun visitSetField(expression: IrSetField) {
            keep(expression.value, expression.symbol.owner.type)
            super.visitSetField(expression)
        }

        override fun visitReturn(expression: IrReturn) {
            (expression.returnTargetSymbol.owner as? IrFunction)?.let {
                keep(expression.value, it.returnType)
            }
            super.visitReturn(expression)
        }

        private fun gift(f: IrFunction, e: IrFunctionAccessExpression) {
            for ((p, a) in f.parameters.zip(e.arguments)) {
                // the library has a value of its own, and that is no image of this app
                if (a == null) continue
                val type = p.type.given()?.resource()
                if (type != null)
                    found.gifts += FileUses.Gift(type, a.accessors(), nameOf(f), at(e))
                // some libraries take an image as `Any`
                else if (!cannotRead(f)) hand(a, p.type, nameOf(f), at(e))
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
    private fun IrSimpleFunction.returned(): Set<String>? = results().map { it.accessors() }.union()

    private fun IrSimpleFunction.results(): List<IrExpression> {
        val all = ArrayList<IrExpression>()
        body?.acceptVoid(
            object : Everything() {
                override fun visitReturn(expression: IrReturn) {
                    if (expression.returnTargetSymbol == symbol) all += expression.value
                    super.visitReturn(expression)
                }
            }
        )
        return all
    }

    /** Null if one of them is, or if there is none. */
    private fun List<Set<String>?>.union(): Set<String>? =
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

    private fun IrExpression.elements(): List<IrExpression> =
        if (this is IrVararg)
            elements.mapNotNull { it as? IrExpression ?: (it as? IrSpreadElement)?.expression }
        else listOf(this)

    /** `Any`, or a `T` that can be anything. */
    private fun IrType.isAnything(): Boolean =
        makeNotNull().isAny() ||
            (classifierOrNull?.owner as? IrTypeParameter)?.superTypes?.all { it.isAnything() } ==
                true

    /** Also `List<Any>`, `Array<Any>` and `() -> Any`. */
    private fun IrType.canHoldAnything(): Boolean =
        isAnything() ||
            (this as? IrSimpleType)?.arguments?.any { it.typeOrNull?.canHoldAnything() != false } ==
                true

    /** `null`, or something like `error("…")` that never gives a value. */
    private fun IrExpression?.isNothing() =
        this is IrConst && value == null || this != null && type.isNothing()

    /** Where the files are if [f] is a `Res.getUri`, of this module or of another one. */
    private fun rootOf(f: IrFunction): String? {
        if (f in passing) return prepared.root
        if (f.name.asString() != "getUri" || !others.has(f)) return null
        val key = Keys.fn(f)
        return others.parts.firstNotNullOfOrNull { p ->
            p.resources?.takeIf { key in it.addressing }?.root
        }
    }

    /** The name of a generated accessor, of this module or of another one. */
    private fun nameOf(p: IrProperty): String? {
        if (p in accessors) return Keys.forAll(Keys.prop(p))
        if (!others.has(p)) return null
        val key = Keys.prop(p)
        return key.takeIf { others.parts.any { key in it.resources?.accessors.orEmpty() } }
    }

    private fun IrExpression.accessors(): Set<String>? =
        results()
            .map { one ->
                when {
                    one is IrConst || one.isNothing() -> emptySet()
                    one is IrCall && one.collects() ->
                        one.arguments
                            .flatMap { it?.elements().orEmpty() }
                            .map { it.accessors() }
                            .union()
                    one is IrCall ->
                        one.symbol.owner.correspondingPropertySymbol
                            ?.owner
                            ?.let(::nameOf)
                            ?.let(::setOf)
                    one is IrGetField ->
                        one.symbol.owner.takeIf { it.isFinal }?.initializer?.expression?.accessors()
                    else -> null
                }
            }
            .union()

    /** `listOf(Res.drawable.a, Res.drawable.b)` */
    private fun IrCall.collects() =
        symbol.owner.kotlinFqName.asString().let { name ->
            COLLECTING.any { name == "kotlin.collections.$it" || name == "kotlin.$it" }
        }

    /** The kind of image or font in this type, also as a type argument, null if there is none. */
    private fun IrType.resource(): String? =
        classFqName?.asString()?.takeIf { it in TYPES }
            ?: (this as? IrSimpleType)?.arguments?.firstNotNullOfOrNull {
                it.typeOrNull?.resource()
            }

    /** What somebody with this value can get from it: of a function only what it returns. */
    private fun IrType.given(): IrType? =
        if (isFunctionTypeOrSubtype() || isSuspendFunction())
            (this as? IrSimpleType)?.arguments?.lastOrNull()?.typeOrNull
        else this

    /** The type parameters in this type, but not those in the type of a function. */
    private fun IrType.parameters(): List<IrTypeParameter> =
        if (isFunctionTypeOrSubtype() || isSuspendFunction()) emptyList()
        else
            listOfNotNull(classifierOrNull?.owner as? IrTypeParameter) +
                (this as? IrSimpleType)?.arguments.orEmpty().flatMap {
                    it.typeOrNull?.parameters().orEmpty()
                }

    private fun IrClass.isReaderClass(): Boolean =
        kotlinFqName.asString() == "${ResourceCalls.COMPOSE_RESOURCES}.ResourceReader" ||
            superTypes.any { it.classOrNull?.owner?.isReaderClass() == true }

    private companion object {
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

        val COLLECTING =
            setOf(
                "arrayOf",
                "listOf",
                "listOfNotNull",
                "mapOf",
                "mutableListOf",
                "mutableMapOf",
                "setOf",
                "to",
            )

        val CASTS =
            setOf(
                IrTypeOperator.CAST,
                IrTypeOperator.IMPLICIT_CAST,
                IrTypeOperator.IMPLICIT_NOTNULL,
                IrTypeOperator.SAFE_CAST,
            )
    }
}
