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

/** Calls [use] for every declaration that this code mentions, also as a type. */
private fun IrElement.mentioned(use: (IrDeclaration) -> Unit) {
    fun type(t: IrType) {
        t.classOrNull?.owner?.let(use)
    }
    acceptVoid(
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
                (expression.symbol.owner as? IrDeclaration)?.let(use)
                super.visitDeclarationReference(expression)
            }
        }
    )
}

/** The outermost declaration around a library declaration and its package, or null for the app. */
private fun libraryPackage(d: IrDeclaration): Pair<IrDeclaration, String>? {
    if (d is IrValueDeclaration) return null
    var x: IrDeclaration = d
    while (true) x = (x.parent as? IrDeclaration) ?: break
    val p = x.parent as? IrPackageFragment ?: return null
    return if (p is IrFile) null else x to p.packageFqName.asString()
}

/**
 * Libraries that the code is only compiled against. The finished app may not contain them, and then
 * it does not contain the files of the app that use them either.
 *
 * @param packages the packages of these libraries
 */
class AbsentLibraries(module: IrModuleFragment, private val packages: Set<String>) {
    private val files: Set<IrFile> =
        if (packages.isEmpty()) emptySet()
        else
            module.files.filterTo(HashSet()) { file ->
                var hit = false
                file.mentioned { d -> hit = hit || libraryPackage(d)?.second in packages }
                hit
            }

    /** Whether the store build has to do without this access. */
    fun affects(n: Native): Boolean =
        packages.isNotEmpty() &&
            (n.file in files || NAME.findAll(n.key).any { inPackage(it.value) })

    private fun inPackage(name: String): Boolean {
        var end = name.length
        while (true) {
            end = name.lastIndexOfAny(charArrayOf('.', '/'), end - 1)
            if (end < 1) return false
            // a package that only starts with the same words is another one
            if (
                name.substring(0, end) in packages &&
                    (name[end] == '/' || name.getOrNull(end + 1)?.isUpperCase() == true)
            )
                return true
        }
    }

    private companion object {
        val NAME = Regex("""[\w$]+(?:[./][\w$]+)+""")
    }
}

/**
 * What the app uses of its libraries. An update most often needs something new from a library that
 * the app already has, so the store build offers all public API of these packages.
 *
 * @param listed packages that the surface file already describes
 * @param absent packages that the finished app may not contain
 */
class LibraryUse(
    module: IrModuleFragment,
    private val listed: Set<String>,
    private val absent: Set<String>,
) {
    /** Packages of Kotlin libraries. */
    val packages = STANDARD.filterTo(HashSet()) { it !in listed }

    /**
     * Used Java, C and Objective-C classes. Their packages are too large to take all of them, and
     * an app that links a class of a newer iOS version does not start on an older one.
     */
    val classes = LinkedHashSet<IrClass>()

    private val interop = HashSet<String>()

    init {
        module.mentioned(::declaration)
        packages -= interop
    }

    private fun declaration(d: IrDeclaration) {
        val (x, name) = libraryPackage(d) ?: return
        if (
            name in listed ||
                name in absent ||
                SKIPPED.any { name == it || name.startsWith("$it.") }
        )
            return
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
