@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.Options
import at.quickme.overdub.compiler.parts.Others
import org.jetbrains.kotlin.backend.common.extensions.*
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.cli.common.messages.*
import org.jetbrains.kotlin.compiler.plugin.*
import org.jetbrains.kotlin.config.*
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.builders.declarations.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.*

/** Library API that updates may use, by what the store build has to generate for it. */
class LibrarySurface {
    /** Functions that are not composable. Composables get their final form from Compose. */
    val plain = ArrayList<IrFunction>()

    /** Names of the composables. */
    val names = HashSet<String>()
    val objs = ArrayList<IrClass>()
    val entries = ArrayList<IrEnumEntry>()
    val types = ArrayList<IrClass>()
    val bridges = ArrayList<IrClass>()

    internal companion object {
        /** Name of the scratch function that Compose rewrites. */
        const val SCRATCH = "overdub\$surface"
    }
}

/**
 * Collects library API for updates. Runs before Compose and puts calls to the composables into a
 * scratch function, so that Compose itself rewrites them to its ABI.
 */
class SurfaceExtension(private val options: Options) : IrGenerationExtension {
    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val o = options.surface
        val found = options.found
        val hf =
            moduleFragment.files.firstOrNull { x ->
                x.declarations.any { it is IrClass && it.kotlinFqName.asString() == o["host"] }
            } ?: return
        val comp =
            pluginContext
                .referenceConstructors(
                    ClassId(FqName("androidx.compose.runtime"), Name.identifier("Composable"))
                )
                .firstOrNull()
        val cs = ArrayList<IrSimpleFunction>()
        fun isC(x: IrSimpleFunction) =
            x.hasAnnotation(FqName("androidx.compose.runtime.Composable")) ||
                x.correspondingPropertySymbol
                    ?.owner
                    ?.getter
                    ?.hasAnnotation(FqName("androidx.compose.runtime.Composable")) == true
        // a plain deprecation warning is still callable; HIDDEN and ERROR are not
        fun gone(x: IrFunction) =
            x.getAnnotation(FqName("kotlin.Deprecated"))?.arguments?.any {
                it is IrGetEnumValue && it.symbol.owner.name.asString() != "WARNING"
            } == true
        fun ok(x: IrFunction): Boolean =
            x.visibility == DescriptorVisibilities.PUBLIC &&
                x.typeParameters.none { it.isReified } &&
                !gone(x) &&
                !(x is IrSimpleFunction &&
                    x.isExternal &&
                    (!x.hasAnnotation(FqName("kotlinx.cinterop.ObjCMethod")) ||
                        x.parameters.any {
                            it.varargElementType != null
                        })) /* variadic Objective-C calls cannot be forwarded */
        fun arr(t: IrType) =
            t.classOrNull?.owner?.name?.asString()?.let {
                it.endsWith("Array") && it != "Array" ||
                    it in setOf("UInt", "ULong", "UByte", "UShort")
            } == true
        fun add(x: IrFunction) {
            if (!ok(x)) return
            if (options.main["clr"] == "1") {
                if (x.name.asString() == "<get-entries>") return
                if (
                    x is IrConstructor &&
                        x.parentAsClass.symbol == pluginContext.irBuiltIns.stringClass
                )
                    return
            }
            if (
                x.parameters
                    .firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
                    ?.let { arr(it.type) } == true ||
                    x.parameters.size > 60 ||
                    x.name.asString() in
                        setOf(
                            "key",
                            "typeOf",
                            "<get-coroutineContext>",
                            "<get-isInitialized>",
                            "enumEntries",
                            "invokeSuspend",
                            "<get-javaClass>",
                            "<get-java>",
                            "suspendCoroutineUninterceptedOrReturn",
                        )
            )
                return
            if (x is IrSimpleFunction && isC(x)) {
                cs.add(x)
                found.names.add(x.name.asString())
            } else found.plain.add(x)
        }
        val explicit = options.api.toSet()
        fun asks(p: FqName, n: Name) = asksForPermission(p.asString(), n.asString())
        /** Such a call is only there if the code of the app has it, or the build asks for it. */
        fun asksUser(c: IrClass, d: IrDeclarationWithName) =
            c.isObjCClass() &&
                asks(c.packageFqName!!, d.name) &&
                explicit.none {
                    it.substringAfter('/').removeSuffix("Meta") ==
                        c.name.asString().removeSuffix("Meta")
                }
        fun cls(c: IrClass) {
            if (
                c.visibility != DescriptorVisibilities.PUBLIC ||
                    c.kind == ClassKind.ANNOTATION_CLASS ||
                    c.hasAnnotation(FqName("kotlin.Deprecated"))
            )
                return
            found.types.add(c)
            if (c.kind == ClassKind.OBJECT) found.objs.add(c)
            for (d in c.declarations) when (d) {
                is IrConstructor -> if (c.kind == ClassKind.CLASS) add(d)
                is IrSimpleFunction -> if (!d.isFakeOverride && !asksUser(c, d)) add(d)
                is IrProperty ->
                    if (
                        !d.isFakeOverride &&
                            !asksUser(c, d) &&
                            !d.isConst &&
                            !d.hasAnnotation(FqName("kotlin.Deprecated"))
                    ) {
                        d.getter?.let { add(it) }
                        d.setter?.let { add(it) }
                    }
                is IrClass -> cls(d)
                is IrEnumEntry -> found.entries.add(d)
                else -> {}
            }
        }
        fun named(entry: String): IrClass? =
            pluginContext
                .referenceClass(
                    ClassId(
                        FqName(entry.substringBefore('/')),
                        FqName(entry.substringAfter('/')),
                        false,
                    )
                )
                ?.owner
        // they offer their own functions, also in a package that a library has, too
        val others = Others("", options.modules).also { it.locate(pluginContext) }
        fun callables(p: FqName, n: Name) {
            val id = CallableId(p, n)
            for (x in pluginContext.referenceFunctions(id)) if (!others.has(x.owner)) add(x.owner)
            for (x in pluginContext.referenceProperties(id)) if (
                !x.owner.isConst && !others.has(x.owner)
            ) {
                x.owner.getter?.let { add(it) }
                x.owner.setter?.let { add(it) }
            }
        }
        val defaults = o["defaults"] != "off"
        val wanted = (if (defaults) LibraryApi.DEFAULT else emptyList()) + options.api
        if (defaults) LibraryApi.INTERFACES.mapNotNullTo(found.bridges) { named(it) }
        val (single, whole) = wanted.distinct().partition { '/' in it }
        val packages = whole.toSortedSet()
        val classes = single.mapNotNullTo(LinkedHashSet()) { named(it) }
        // what `SFSpeechRecognizer.requestAuthorization` calls is in SFSpeechRecognizerMeta
        for (it in single) if (named(it)?.isObjCClass() == true)
            named(it + "Meta")?.let(classes::add)
        if (o["libraries"] != "off") {
            val used = LibraryUse(moduleFragment, options.absentPackages, others::has)
            packages += used.packages
            // The module that starts the app offers these for all others.
            if ("part" in options.main) packages -= LibraryApi.DEFAULT.toSet() - options.api.toSet()
            // An Objective-C class lists everything that it inherits as well.
            used.classes.filterTo(classes) {
                it.isObjCClass() || it.declarations.size <= LibraryUse.LARGE
            }
        }
        for (entry in single) {
            val p = FqName(entry.substringBefore('/'))
            val n = Name.identifier(entry.substringAfter('/'))
            // The loop below leaves out what asks for permission.
            if (p.asString() !in packages || asks(p, n)) callables(p, n)
        }
        val names = LibraryNames(pluginContext)
        for (p in packages) {
            val pk = FqName(p)
            if (p !in LibraryApi.WITHOUT_CLASSES)
                for (n in names.classes(pk)) pluginContext
                    .referenceClass(ClassId(pk, n))
                    ?.owner
                    // The aliases of the standard library, such as HashMap, are its API as well.
                    ?.takeIf { it.kotlinFqName.parent() == pk || p.startsWith("kotlin.") }
                    ?.takeUnless(others::has)
                    ?.let { classes.add(it) }
            for (n in names.callables(pk)) if (!p.startsWith("platform.") || !asks(pk, n))
                callables(pk, n)
        }
        classes.forEach(::cls)
        if (cs.isEmpty() || comp == null) return
        val b = pluginContext.irBuiltIns
        val sf =
            pluginContext.irFactory.buildFun {
                name = Name.identifier(LibrarySurface.SCRATCH)
                returnType = b.unitType
                visibility = DescriptorVisibilities.INTERNAL
            }
        sf.parent = hf
        hf.declarations.add(sf)
        sf.annotations =
            listOf(IrAnnotationImpl.fromSymbolOwner(comp.owner.parentAsClass.defaultType, comp))
        sf.body =
            DeclarationIrBuilder(pluginContext, sf.symbol).irBlockBody {
                for (x in cs) {
                    val c = irCall(x.symbol) as IrCall
                    for (i in x.typeParameters.indices) c.typeArguments[i] = b.anyNType
                    for ((i, p) in x.parameters.withIndex()) if (p.varargElementType != null)
                        c.arguments[i] = irVararg(p.varargElementType!!, emptyList())
                    else if (p.defaultValue == null)
                        c.arguments[i] =
                            irImplicitCast(
                                irNull(),
                                if (p.kind == IrParameterKind.DispatchReceiver)
                                    x.parentAsClass.symbol.starProjectedType
                                else p.type,
                            )
                    +c
                }
            }
    }
}
