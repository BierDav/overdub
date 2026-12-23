@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.fir.backend.Fir2IrComponents
import org.jetbrains.kotlin.fir.resolve.providers.FirSymbolProvider
import org.jetbrains.kotlin.fir.resolve.providers.impl.FirCachingCompositeSymbolProvider
import org.jetbrains.kotlin.fir.resolve.providers.impl.FirCompositeSymbolProvider
import org.jetbrains.kotlin.fir.resolve.providers.symbolProvider
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * What the app uses of its libraries. An update most often needs something new from a library that
 * the app already has, so the store build offers all public API of these packages.
 *
 * @param listed packages that the surface file already describes
 */
class LibraryUse(module: IrModuleFragment, private val listed: Set<String>) {
    /** Packages of Kotlin libraries. */
    val packages = STANDARD.filterTo(HashSet()) { it !in listed }

    /**
     * Used Java, C and Objective-C classes. Their packages are too large to take all of them, and
     * an app that links a class of a newer iOS version does not start on an older one.
     */
    val classes = LinkedHashSet<IrClass>()

    private val interop = HashSet<String>()

    init {
        module.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitClass(declaration: IrClass) {
                    declaration.superTypes.forEach(::type)
                    super.visitClass(declaration)
                }

                override fun visitFunction(declaration: IrFunction) {
                    declaration.parameters.forEach { type(it.type) }
                    type(declaration.returnType)
                    super.visitFunction(declaration)
                }

                override fun visitExpression(expression: IrExpression) {
                    type(expression.type)
                    super.visitExpression(expression)
                }

                override fun visitDeclarationReference(expression: IrDeclarationReference) {
                    (expression.symbol.owner as? IrDeclaration)?.let(::declaration)
                    super.visitDeclarationReference(expression)
                }
            }
        )
        packages -= interop
    }

    private fun type(t: IrType) {
        t.classOrNull?.owner?.let(::declaration)
    }

    private fun declaration(d: IrDeclaration) {
        if (d is IrValueDeclaration) return
        var x: IrDeclaration = d
        while (true) x = (x.parent as? IrDeclaration) ?: break
        val p = x.parent as? IrPackageFragment ?: return
        if (p is IrFile) return
        val name = p.packageFqName.asString()
        if (name in listed || SKIPPED.any { name == it || name.startsWith("$it.") }) return
        if (x.isFromC() || name.startsWith("platform.")) interop.add(name)
        if (
            x is IrClass &&
                (name in interop ||
                    x.origin == IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB)
        )
            classes.add(x)
        else packages.add(name)
    }

    private fun IrDeclaration.isFromC(): Boolean =
        this is IrFunction && isInterop() ||
            this is IrClass && (hasAnnotation(OBJC_CLASS) || isNativePointed())

    companion object {
        /** Java classes with more members are mostly bindings of native libraries. */
        const val LARGE = 300

        /** Small parts of the standard library that every app has. */
        private val STANDARD =
            listOf("kotlin.io.encoding", "kotlin.random", "kotlin.time", "kotlin.uuid")
        private val SKIPPED =
            listOf("kotlin", "kotlinx.cinterop", "cnames", "objcnames", "at.quickme.overdub")
        private val OBJC_CLASS = FqName("kotlinx.cinterop.ExternalObjCClass")
    }
}

/** Lists what a package contains. The plugin API can only look up names that are known. */
class LibraryNames(context: IrPluginContext) {
    private val providers: List<FirSymbolProvider> =
        context.javaClass.declaredFields
            .firstNotNullOfOrNull {
                it.isAccessible = true
                it.get(context) as? Fir2IrComponents
            }
            ?.let { parts(it.session.symbolProvider) }
            ?: error("Overdub: this version of the Kotlin compiler is not supported")

    private fun parts(p: FirSymbolProvider): List<FirSymbolProvider> =
        when (p) {
            is FirCompositeSymbolProvider -> p.providers.flatMap(::parts)
            is FirCachingCompositeSymbolProvider -> p.providers.flatMap(::parts)
            else -> listOf(p)
        }

    fun classes(p: FqName): Set<Name> =
        providers.flatMapTo(sortedSetOf()) {
            it.symbolNamesProvider.getTopLevelClassifierNamesInPackage(p).orEmpty()
        }

    fun callables(p: FqName): Set<Name> =
        providers.flatMapTo(sortedSetOf()) {
            it.symbolNamesProvider.getTopLevelCallableNamesInPackage(p).orEmpty()
        }
}
