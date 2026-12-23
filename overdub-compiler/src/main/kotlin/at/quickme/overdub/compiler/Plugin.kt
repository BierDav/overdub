@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler

import java.io.File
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
import org.jetbrains.kotlin.platform.jvm.isJvm

class Opts {
    val m = HashMap<String, String>()
}

val OPTS = CompilerConfigurationKey<Opts>("overdub options")

class OverdubCli : CommandLineProcessor {
    override val pluginId = "at.quickme.overdub"
    override val pluginOptions =
        listOf(
                "mode",
                "host",
                "manifest",
                "out",
                "surface",
                "label",
                "report",
                "names",
                "also",
                "cls",
                "repl",
                "full",
                "keep",
                "resources",
                "absent",
            )
            .map { CliOption(it, "<v>", it, false, false) }

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        val m = configuration.get(OPTS) ?: Opts().also { configuration.put(OPTS, it) }
        m.m[option.optionName] = value
    }
}

class OverdubRegistrar : CompilerPluginRegistrar() {
    override val pluginId = "at.quickme.overdub"
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val o = configuration.get(OPTS)?.m ?: return
        IrGenerationExtension.registerExtension(
            OverdubExt(
                o,
                configuration.get(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY)
                    ?: MessageCollector.NONE,
            )
        )
    }
}

/**
 * Separate plugin id, runs before Compose: puts calls to the chosen library composables into a
 * scratch function, so that Compose itself rewrites them to its ABI.
 */
class SurfaceCli : CommandLineProcessor {
    override val pluginId = "at.quickme.overdub.surface"
    override val pluginOptions =
        listOf("host", "surface", "libraries", "absent").map {
            CliOption(it, "<v>", it, false, false)
        }

    override fun processOption(
        option: AbstractCliOption,
        value: String,
        configuration: CompilerConfiguration,
    ) {
        val m = configuration.get(SOPTS) ?: Opts().also { configuration.put(SOPTS, it) }
        m.m[option.optionName] = value
    }
}

val SOPTS = CompilerConfigurationKey<Opts>("overdub surface options")

class SurfaceRegistrar : CompilerPluginRegistrar() {
    override val pluginId = "at.quickme.overdub.surface"
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        val o = configuration.get(SOPTS)?.m ?: return
        IrGenerationExtension.registerExtension(SurfaceExt(o))
    }
}

private fun absentPackages(o: Map<String, String>): Set<String> =
    o["absent"]?.let { File(it).readLines().toSet() }.orEmpty()

private val TEXTS =
    listOf("StringResource", "PluralStringResource", "StringArrayResource").map {
        FqName("org.jetbrains.compose.resources.$it")
    }

class Item(
    val key: String,
    val kind: String,
    val fn: IrFunction?,
    val e: IrElement?,
    val params: List<IrValueDeclaration>,
    val owner: IrDeclaration,
) {
    /** Initializer of a static `val`: can be run again when a patch arrives in the running app. */
    fun reinit() =
        kind == "init" &&
            params.isEmpty() &&
            (owner as IrField).correspondingPropertySymbol?.owner.let {
                it != null && !it.isVar && !it.isDelegated
            }

    var g: GFn? = null
    var bad: String? = null
    var hash = ""
    var id = -1
    /** Why some code of this item has no bytecode; its hash is then taken from the IR text. */
    var why: String? = null
    val loc: String
        get() = at.quickme.overdub.compiler.loc(owner)
}

class OverdubExt(val o: Map<String, String>, val log: MessageCollector) : IrGenerationExtension {
    private fun info(s: String) = log.report(CompilerMessageSeverity.WARNING, "[overdub] $s")

    private fun appClasses(m: IrModuleFragment): List<IrClass> {
        val r = ArrayList<IrClass>()
        fun go(d: IrDeclaration) {
            if (d is IrClass) {
                r.add(d)
                d.declarations.forEach { go(it) }
            }
            if (d is IrEnumEntry) d.correspondingClass?.let { go(it) }
        }
        for (f in m.files) f.declarations.forEach { go(it) }
        return r
    }

    private fun skipFile(f: IrFile) = f.packageFqName.asString() == "at.quickme.overdub.templates"

    /**
     * Generated accessor of a Compose resource.
     *
     * @param content changes with what the resource contains. All texts of a language share one
     *   file, so a text can move in it without a change. The installed app then finds it at the old
     *   place in its own file, and its own accessor is still right.
     * @param code changes with everything the accessor knows: path, offset, size, qualifiers, hash
     */
    private class Res(
        val p: IrProperty,
        val path: String,
        val content: String,
        val code: String,
        val items: List<IrConstructorCall>,
        val hash: Int?,
    ) {
        val isText = p.getter?.returnType?.classFqName in TEXTS
    }

    private fun resources(m: IrModuleFragment, t: Safety): Map<String, Res> {
        val r = LinkedHashMap<String, Res>()
        for (f in m.files) for (p in f.declarations.filterIsInstance<IrProperty>()) {
            val sb = StringBuilder()
            val unmoved = StringBuilder()
            val items = ArrayList<IrConstructorCall>()
            var path = ""
            fun name(e: IrConstructorCall) = e.symbol.owner.parentAsClass.kotlinFqName.asString()
            p.acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitConstructorCall(expression: IrConstructorCall) {
                        if (name(expression) != "org.jetbrains.compose.resources.ResourceItem")
                            return super.visitConstructorCall(expression)
                        items.add(expression)
                        sb.append(t.text(expression)).append(';')
                        for (a in expression.arguments) if (
                            a?.type?.isLong() != true
                        ) // offset, size
                         unmoved.append(t.text(a)).append(';')
                        expression.acceptVoid(
                            object : IrVisitorVoid() {
                                override fun visitElement(element: IrElement) {
                                    element.acceptChildrenVoid(this)
                                }

                                override fun visitConst(expression: IrConst) {
                                    (expression.value as? String)?.let {
                                        if ('/' in it || '.' in it)
                                            path = it.substringAfter("generated.resources/")
                                    }
                                }
                            }
                        )
                    }
                }
            )
            val hash =
                (p.annotations +
                        p.backingField?.annotations.orEmpty() +
                        p.getter?.annotations.orEmpty())
                    .firstOrNull {
                        name(it) == "org.jetbrains.compose.resources.ResourceContentHash"
                    }
            // A build script can rewrite the accessors into a shorter form without ResourceItem
            // calls; the hash still marks them.
            if (sb.isEmpty()) {
                if (hash == null) continue
                p.backingField?.initializer?.let { sb.append(t.text(it.expression)) }
                // the short form of a text contains its place
                if (p.getter?.returnType?.classFqName !in TEXTS) unmoved.append(sb)
            }
            if (hash != null)
                "hash ${(hash.arguments[0] as? IrConst)?.value}"
                    .let {
                        sb.append(it)
                        unmoved.append(it)
                    }
            fun short(x: CharSequence) = Integer.toHexString(x.toString().hashCode()) + x.length
            r[Keys.prop(p)] =
                Res(
                    p,
                    path,
                    short(if (hash == null) sb else unmoved),
                    short(sb),
                    items,
                    (hash?.arguments?.get(0) as? IrConst)?.value as? Int,
                )
        }
        return r
    }

    // ---- host glue: files and declarations that always stay native, also when a full patch swaps
    // the rest of the module
    private val keepRe = o["keep"]?.let(::Regex)

    private fun kept(d: IrDeclaration): Boolean {
        var x: IrDeclaration = d
        while (true) {
            val n =
                when (x) {
                    is IrClass -> x.kotlinFqName.asString()
                    is IrProperty -> x.name.asString()
                    is IrSimpleFunction ->
                        (x.correspondingPropertySymbol?.owner?.name ?: x.name).asString()
                    else -> null
                }
            if (n != null && (x.parent is IrFile || x is IrClass) && keepRe?.matches(n) == true)
                return true
            val p = x.parent
            if (p is IrFile)
                return keepRe?.matches(p.fileEntry.name.substringAfterLast('/')) == true ||
                    skipFile(p)
            x = p as? IrDeclaration ?: return false
        }
    }

    private val glued = HashSet<IrFunction>()

    /** Uses of swapped declarations in glue code: [f] gets the place, the used declaration. */
    private fun glueUses(
        m: IrModuleFragment,
        host: IrClass,
        f: (IrDeclaration, IrDeclaration) -> Unit,
    ) {
        for (fi in m.files) if (!skipFile(fi)) {
            fun go(d: IrDeclaration) {
                if (d === host) return
                if (!kept(d)) {
                    if (d is IrClass) d.declarations.forEach { go(it) }
                    return
                }
                fun t(x: IrType?) {
                    val c = x?.classOrNull?.owner ?: return
                    if (c.outerFile()?.module === m && !c.isInsideCode() && !kept(c)) f(d, c)
                } // type arguments do not matter: nobody checks them at run time
                d.acceptVoid(
                    object : IrVisitorVoid() {
                        override fun visitElement(element: IrElement) {
                            element.acceptChildrenVoid(this)
                        }

                        override fun visitClass(declaration: IrClass) {
                            declaration.superTypes.forEach { t(it) }
                            super.visitClass(declaration)
                        }

                        override fun visitFunction(declaration: IrFunction) {
                            declaration.parameters.forEach {
                                if (it.kind != IrParameterKind.DispatchReceiver) t(it.type)
                            }
                            t(declaration.returnType)
                            super.visitFunction(declaration)
                        }

                        override fun visitConstructorCall(expression: IrConstructorCall) {
                            t(expression.type)
                            super.visitConstructorCall(expression)
                        }

                        override fun visitGetEnumValue(expression: IrGetEnumValue) {
                            t(expression.type)
                            super.visitGetEnumValue(expression)
                        }

                        override fun visitGetObjectValue(expression: IrGetObjectValue) {
                            t(expression.type)
                            super.visitGetObjectValue(expression)
                        } // the object itself as a value, not only a call on it

                        override fun visitCall(expression: IrCall) {
                            val x = expression.symbol.owner.real()
                            if (x.outerFile()?.module === m && !x.isInsideCode() && !kept(x))
                                f(d, x)
                            t(expression.type)
                            for ((i, a) in expression.arguments.withIndex()) if (
                                !(i == 0 &&
                                    a is IrGetObjectValue &&
                                    x.dispatchReceiverParameter != null)
                            )
                                a?.acceptVoid(this)
                        }
                    }
                )
            }
            fi.declarations.forEach { go(it) }
        }
    }

    /** @param entry whether the installed app has an entry for this default accessor */
    private fun items(
        m: IrModuleFragment,
        host: IrClass,
        g: Gen,
        entry: (IrFunction) -> Boolean = { false },
    ): List<Item> {
        val r = ArrayList<Item>()
        fun fn(f: IrFunction) {
            if (
                f.body == null ||
                    f.body is IrSyntheticBody ||
                    f.isExpect ||
                    (f is IrSimpleFunction && (f.isFakeOverride || f.isExternal))
            )
                return
            if (f is IrSimpleFunction && f.isDefaultAccessor() && f !in glued && !entry(f)) return
            r.add(Item(Keys.fn(f), "fn", f, null, f.parameters, f))
        }
        fun fld(fl: IrField, c: IrClass?) {
            val i = fl.initializer?.expression ?: return
            if (i is IrConst) return
            if (fl.correspondingPropertySymbol?.owner?.isConst == true) return
            r.add(
                Item(
                    "init:" + Keys.fld(fl),
                    "init",
                    null,
                    i,
                    if (c == null || fl.isStatic) emptyList()
                    else listOf(c.thisReceiver!!) + c.primaryConstructor?.parameters.orEmpty(),
                    fl,
                )
            )
        }
        fun decl(d: IrDeclaration, c: IrClass?) {
            when (d) {
                is IrConstructor ->
                    if (c?.isExtendable() == true && d.delegation() != null)
                        r.add(
                            Item(
                                "ctor:" + Keys.fn(d),
                                "ctor",
                                null,
                                d.body,
                                listOf(c.thisReceiver!!) + d.parameters,
                                d,
                            )
                        )
                is IrFunction -> fn(d)
                is IrProperty -> {
                    d.backingField?.let { fld(it, c) }
                    d.getter?.let { fn(it) }
                    d.setter?.let { fn(it) }
                }
                is IrField -> fld(d, c)
                is IrAnonymousInitializer ->
                    r.add(
                        Item(
                            "init#" +
                                Keys.cls(c!!) +
                                "." +
                                c.declarations
                                    .filterIsInstance<IrAnonymousInitializer>()
                                    .indexOf(d),
                            "anon",
                            null,
                            d.body,
                            listOf(c.thisReceiver!!) + c.primaryConstructor?.parameters.orEmpty(),
                            d,
                        )
                    )
                is IrClass ->
                    if (d !== host && d.kind != ClassKind.ANNOTATION_CLASS && !d.isExpect)
                        for (x in d.declarations) {
                            // the classes inside of a replaced object can stay
                            if (x is IrClass || !g.isInterp(d)) decl(x, d)
                        }
                is IrEnumEntry -> d.correspondingClass?.let { decl(it, c) }
                else -> {}
            }
        }
        for (f in m.files) if (!skipFile(f)) f.declarations.forEach { decl(it, null) }
        return r
    }

    private fun constKey(f: IrFunction): String {
        if (f !is IrSimpleFunction || !f.isDefaultAccessor()) return ""
        val p = f.correspondingPropertySymbol?.owner ?: return ":D"
        return ":D" + (kept[p] ?: propSig(p))
    }

    /**
     * Fields that an extended class keeps, with their signature in the installed app. Only a
     * constructor cares about another start value, not everyone who reads the field.
     */
    private val kept = HashMap<IrProperty, String>()

    /** The manifest has one entry per line and tabs between its columns. */
    private fun String.oneLine() = if (any { it < ' ' }) sha(this) else this

    /**
     * The installed app keeps the value of a top-level property in the class of its file. If the
     * property has moved to another file, the patch has to bring its own.
     */
    private fun staticSig(p: IrProperty) =
        propSig(p) + ((p.parent as? IrFile)?.let { "@" + File(it.fileEntry.name).name } ?: "")

    /** A field keeps its value in the installed class as long as this stays the same. */
    private fun fieldKey(f: IrField) =
        Keys.cls(f.parentAsClass) + "." + f.name + ":" + Keys.ty(f.type)

    private fun fieldSig(f: IrField) =
        f.correspondingPropertySymbol?.owner?.let(::propSig) ?: Keys.ty(f.type)

    private fun delegationSig(c: IrConstructor) = sha(txt!!.text(c.delegation()))

    private fun propSig(p: IrProperty): String {
        val i = p.backingField?.initializer?.expression
        return (p.backingField?.let { Keys.ty(it.type) } ?: "-") +
            (if (i is IrConst) "=" + i.value.toString().oneLine() else "") +
            (if (p.isLateinit) "L" else "")
    }

    private var txt: Safety? = null

    /** Everything about a class that native code relies on without calling it. */
    private fun shape(c: IrClass): String {
        val sb = StringBuilder(base(c))
        for (d in c.declarations) when (d) {
            is IrProperty ->
                if (c.kind != ClassKind.OBJECT && d.backingField != null)
                    sb.append(d.name).append(propSig(d))
            is IrField -> sb.append(d.name).append(Keys.ty(d.type))
            is IrConstructor ->
                sb.append(Keys.fn(d)).append(d.isPrimary).append(sha(txt!!.text(d.body)))
            is IrAnonymousInitializer -> if (c.kind != ClassKind.OBJECT) sb.append("{}")
            else -> {}
        }
        return sha(sb.toString())
    }

    /**
     * Members that native code finds through the object: open or abstract ones and overrides.
     *
     * @return the function and what must stay the same about it
     */
    private fun members(c: IrClass): Map<IrSimpleFunction, String> =
        c.declarations
            .flatMap { d ->
                when (d) {
                    is IrProperty -> listOfNotNull(d.getter, d.setter)
                    is IrSimpleFunction -> listOf(d)
                    else -> emptyList()
                }
            }
            .filter {
                !it.isFakeOverride &&
                    (it.modality != Modality.FINAL || it.overriddenSymbols.isNotEmpty())
            }
            .associateWith { "${it.modality}${if (it.isDefaultAccessor()) " default" else ""}" }

    private class Member(val sig: String, val overrides: List<String>)

    /** The part of the shape that a patch cannot change without replacing the class. */
    private fun base(c: IrClass): String {
        val sb = StringBuilder()
        sb.append(c.kind)
            .append(c.modality)
            .append(c.isInner)
            .append(c.isData)
            .append(c.superTypes.map { Keys.tyFull(it) })
        for (d in c.declarations) if (d is IrEnumEntry)
            sb.append(d.name).append(sha(txt!!.text(d.initializerExpression)))
        return sha(sb.toString())
    }

    private fun statProps(cs: List<IrClass>, m: IrModuleFragment) =
        m.files
            .filter { !skipFile(it) }
            .flatMap { it.declarations.filterIsInstance<IrProperty>() } +
            cs.filter { it.kind == ClassKind.OBJECT }
                .flatMap { it.declarations.filterIsInstance<IrProperty>() }

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val m = moduleFragment
        val mode = o["mode"] ?: return
        val jvm = pluginContext.platform?.isJvm() == true
        val classes = appClasses(m)
        val host =
            classes.firstOrNull { it.kotlinFqName.asString() == o["host"] }
                ?: run {
                    log.report(
                        CompilerMessageSeverity.ERROR,
                        "[overdub] host object ${o["host"] ?: "(option 'host' is missing)"} not found in this module",
                    )
                    return
                }
        val scratch =
            host.file.declarations.filterIsInstance<IrSimpleFunction>().firstOrNull {
                it.name.asString() == "overdub\$surface"
            }
        if (scratch != null) host.file.declarations.remove(scratch)
        val surface = ArrayList<IrFunction>(SurfaceExt.plain)
        SurfaceExt.plain.clear()
        val zeros =
            ArrayList<
                Pair<IrExpression, Any?>
            >() // placeholders Compose passes for omitted value-class arguments
        scratch?.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitCall(expression: IrCall) {
                    val f = expression.symbol.owner
                    if (f.name.asString() in SurfaceExt.names) surface.add(f)
                    if (f.name.asString() == "<unsafe-coerce>")
                        (expression.arguments[0] as? IrConst)?.let { c ->
                            if (
                                c.value != null &&
                                    expression.type.classOrNull?.owner?.isValue == true
                            )
                                zeros.add(expression to c.value)
                        }
                    super.visitCall(expression)
                }

                override fun visitConstructorCall(expression: IrConstructorCall) {
                    if (expression.symbol.owner.parentAsClass.isValue)
                        surface.add(expression.symbol.owner)
                    super.visitConstructorCall(expression)
                } // Kotlin/Native form of the same placeholder

                override fun visitContainerExpression(expression: IrContainerExpression) {
                    if (expression.isZero()) zeros.add(expression to null)
                    super.visitContainerExpression(expression)
                }
            }
        )
        val templates =
            m.files
                .filter { skipFile(it) }
                .flatMap { it.declarations.filterIsInstance<IrSimpleFunction>() }
        val rt = { n: String ->
            pluginContext
                .referenceFunctions(CallableId(FqName("at.quickme.overdub"), Name.identifier(n)))
                .single()
                .owner
        }
        val locals: (IrClass) -> Boolean = { it.isInsideCode() }
        if (mode == "patch") {
            patch(m, classes, host, templates, rt, jvm, pluginContext)
            return
        }
        val takesTexts = Texts.connect(m, pluginContext)
        val absent = AbsentLibraries(m, absentPackages(o))
        val g =
            Gen(
                    jvm,
                    m,
                    emptySet(),
                    emptySet(),
                    HashMap<String, IrSimpleFunction>(),
                    rt,
                    pluginContext.irBuiltIns,
                )
                .also {
                    it.refs = refs(pluginContext)
                    it.absent = absent
                }
        for (t in templates) (g.templates as HashMap)[g.tkey(t)] = t
        findGlued(m, host)
        val its = items(m, host, g)
        for (i in its) build(g, i)
        txt = Safety(g, ::constKey)
        // a second translation where the whole module exists only in the patch: what it needs must
        // be reachable for a full patch. Test mode cls=all runs it.
        var full: Full? = null
        if (o["repl"] != "off") {
            val x = Full(m, classes, host, g.templates, rt, jvm, pluginContext, null)
            full = x
            for ((k, v) in x.g.natives) if ("'" !in k) g.natives.getOrPut(k) { v }
            // and every class alone, as after a change of its layout: its app supertypes stay
            // native
            for (c in classes) if (
                !c.isInsideCode() &&
                    c !== host &&
                    !skipFile(c.file) &&
                    c.kind != ClassKind.ANNOTATION_CLASS &&
                    c.kind != ClassKind.INTERFACE &&
                    !c.isExpect
            ) {
                val y =
                    Gen(jvm, m, setOf(c), emptySet(), g.templates, rt, pluginContext.irBuiltIns)
                        .also { it.refs = refs(pluginContext) }
                try {
                    y.cls(c, emptyMap())
                    for (k in c.constructors) y.ctorFn(k, emptyMap(), Unit)
                    y.drain()
                } catch (e: Exception) {
                    try {
                        y.drain()
                    } catch (e2: Exception) {}
                }
                for ((k, v) in y.natives) if ("'" !in k) g.natives.getOrPut(k) { v }
            }
            Keys.isInterp = g::isInterp
        }
        // JVM/Android: an inline composable needs a thunk for every combination of omitted
        // arguments
        for (n in g.natives.values.filter { it.kind == "call" && it.key.endsWith(";") }) {
            @Suppress("UNCHECKED_CAST") val used = n.extra as? Map<Int, Int> ?: continue
            val f = n.target as IrSimpleFunction
            val (at, _) = used.entries.singleOrNull() ?: continue
            var all = 0
            for (x in g.natives.values) if (x.target === f)
                all = all or ((x.extra as? Map<*, *>)?.get(at) as? Int ?: 0)
            f.parameters
                .filter { it.kind == IrParameterKind.Regular }
                .forEachIndexed { i, p -> if (p.defaultValue != null) all = all or (1 shl i) }
            if (Integer.bitCount(all) > 5) continue
            var bits = all
            while (true) {
                g.native(
                    Native(
                        n.key.substringBeforeLast('#') + "#$at=$bits;",
                        n.file,
                        "call",
                        f,
                        n.mask,
                        n.targs,
                        suspend = n.suspend,
                        extra = mapOf(at to bits),
                    )
                )
                if (bits == 0) break
                bits = (bits - 1) and all
            }
        }
        // everything the app declares must be reachable for future patches
        fun file(d: IrDeclaration) = d.outerFile()
        fun reg(n: Native) {
            g.native(n)
        }
        for (c in classes) {
            if (
                c === host || c.isInsideCode() || c.kind == ClassKind.ANNOTATION_CLASS || c.isExpect
            )
                continue
            if (skipFile(c.outerFile() ?: continue)) {
                for (d in c.declarations) if (d is IrConstructor)
                    reg(Native("new:" + Keys.fn(d), file(c), "new", d))
                continue
            }
            reg(Native("is:" + Keys.cls(c), file(c), "is", c))
            if (c.kind == ClassKind.OBJECT) reg(Native("obj:" + Keys.cls(c), file(c), "obj", c))
            for (d in c.declarations) {
                if (d is IrEnumEntry)
                    reg(Native("entry:" + Keys.cls(c) + "." + d.name, file(c), "entry", d))
                if (
                    d is IrConstructor &&
                        c.modality != Modality.ABSTRACT &&
                        c.modality != Modality.SEALED &&
                        c.kind == ClassKind.CLASS
                )
                    reg(Native("new:" + Keys.fn(d), file(c), "new", d))
            }
        }
        // a bridge for every open app class and interface, so that a patch may add implementations
        // and subclasses
        if (o["repl"] != "off")
            for (c in classes) {
                if (
                    c === host ||
                        c.isInsideCode() ||
                        c.kind == ClassKind.ANNOTATION_CLASS ||
                        c.isExpect ||
                        skipFile(c.outerFile() ?: continue)
                )
                    continue
                if (jvm)
                    reg(
                        Native(
                            "arr:" + Keys.ty(c.symbol.starProjectedType),
                            file(c),
                            "arr",
                            c.symbol.starProjectedType,
                        )
                    )
                if (c.isValue) continue
                if (c.kind == ClassKind.CLASS && c.modality != Modality.FINAL)
                    for (d in c.declarations) for (x in
                        when (d) {
                            is IrSimpleFunction -> listOf(d)
                            is IrProperty -> listOfNotNull(d.getter, d.setter)
                            else -> emptyList()
                        }) if (
                        x.modality == Modality.OPEN &&
                            x.real().let { it.body != null && !it.isFakeOverride && g.isApp(it) }
                    )
                        reg(
                            Native(
                                "super:bridge:" + Keys.cls(c) + "|." + Keys.fn(x.real()),
                                file(c),
                                "superB",
                                x.real(),
                                sup = c.symbol,
                                suspend = x.isSuspend,
                                extra = "bridge:" + Keys.cls(c) + "|",
                            )
                        )
                if (c.kind == ClassKind.INTERFACE)
                    reg(
                        Native(
                            "bridge:|" + Keys.cls(c),
                            file(c),
                            "bridge",
                            null,
                            extra = Pair(null as IrClass?, listOf(c)),
                        )
                    )
                else if (c.kind == ClassKind.CLASS && c.modality != Modality.FINAL)
                    for (ct in c.declarations.filterIsInstance<IrConstructor>()) if (
                        ct.visibility != DescriptorVisibilities.PRIVATE
                    )
                        reg(
                            Native(
                                "bridge:" + Keys.cls(c) + "|#" + Keys.fn(ct),
                                file(c),
                                "bridge",
                                ct,
                                extra = Pair(c as IrClass?, emptyList<IrClass>()),
                            )
                        )
            }
        // whatever a patch needs to extend a class instead of replacing it
        for (c in classes) if (c !== host && c.isExtendable() && !skipFile(c.file)) {
            reg(Native("gx:" + Keys.cls(c), file(c), "gx", c))
            reg(Native("sx:" + Keys.cls(c), file(c), "sx", c))
            for (f in c.instanceFields()) for (k in listOf("gf", "sf")) reg(
                Native("$k:" + Keys.fld(f), file(c), k, f)
            )
            if (c.modality == Modality.FINAL && !c.isInner) {
                for (k in c.constructors) k.creation(g::isApp)?.let(::reg)
                val sup =
                    c.superTypes
                        .mapNotNull { it.classOrNull?.owner }
                        .firstOrNull { it.kind == ClassKind.CLASS && !it.isAny() }
                // with another constructor of the base class than today
                for (k in sup?.constructors.orEmpty()) if (
                    k.visibility == DescriptorVisibilities.PUBLIC && k.parameters.size < 60
                )
                    reg(created(c, k, 0))
            }
        }
        for (p in statProps(classes, m)) p.backingField?.let { f ->
            if (p.isVar && !p.isDelegated)
                for (k in listOf("gf", "sf")) reg(Native("$k:" + Keys.fld(f), file(p), k, f))
        }
        fun fnThunk(f: IrFunction) {
            if (f !is IrSimpleFunction || f.isFakeOverride || f.isInline || f.isExpect) return
            if (
                f.parentClassOrNull?.isInsideCode() == true ||
                    f.parentClassOrNull?.kind == ClassKind.ANNOTATION_CLASS
            )
                return
            reg(Native("call:" + Keys.fn(f), file(f), "call", f, suspend = f.isSuspend))
        }
        fun walk(d: IrDeclaration) {
            when (d) {
                is IrSimpleFunction -> fnThunk(d)
                is IrProperty -> {
                    if (!d.isConst) {
                        d.getter?.let { fnThunk(it) }
                        d.setter?.let { fnThunk(it) }
                    }
                }
                is IrClass -> if (d !== host) d.declarations.forEach { walk(it) }
                is IrEnumEntry -> d.correspondingClass?.declarations?.forEach { walk(it) }
                else -> {}
            }
        }
        for (f in m.files) if (!skipFile(f)) f.declarations.forEach { walk(it) }
        // serializers a later patch may put together
        for ((p, n) in
            listOf(
                    "ListSerializer",
                    "SetSerializer",
                    "MapSerializer",
                    "serializer",
                    "<get-nullable>",
                )
                .flatMap { n ->
                    refs(pluginContext)("kotlinx.serialization.builtins", n).map { it to n }
                }) if (p.typeParameters.none { it.isReified }) {
            reg(Native("call:" + Keys.fn(p), null, "call", p))
            if (n == "serializer")
                p.parameters
                    .firstOrNull()
                    ?.type
                    ?.classOrNull
                    ?.owner
                    ?.takeIf { it.kind == ClassKind.OBJECT }
                    ?.let { reg(Native("obj:" + Keys.cls(it), null, "obj", it)) }
        }
        pluginContext
            .referenceClass(ClassId(FqName("kotlinx.serialization.json"), Name.identifier("Json")))
            ?.owner
            ?.functions
            ?.filter {
                it.name.asString() in setOf("encodeToString", "decodeFromString") &&
                    !it.isInline &&
                    !it.isFakeOverride
            }
            ?.forEach { reg(Native("call:" + Keys.fn(it), null, "call", it)) }
        for (n in
            listOf(
                "ieeeEq",
                "spreadNew",
                "spreadAdd",
                "spreadAll",
                "spreadSize",
                "spreadFill",
                "unsignedArr",
                "ofPatch",
                "enumCopy",
                "enumByName",
                "enumList",
            )) {
            val s = rt(n)
            reg(Native("call:" + Keys.fn(s), null, "call", s))
        }
        // what the compiler itself calls for an exhaustive `when` without `else`; an app without
        // one could otherwise never get its first
        for (f in refs(pluginContext)("kotlin.internal", "throwNoWhenBranchMatchedException")) reg(
            Native("call:" + Keys.fn(f), null, "call", f)
        )
        pluginContext
            .referenceProperties(
                CallableId(FqName("kotlin.coroutines"), Name.identifier("coroutineContext"))
            )
            .singleOrNull()
            ?.owner
            ?.getter
            ?.let { reg(Native("call:" + Keys.fn(it), null, "call", it, suspend = true)) }
        for (f in m.files) if (!skipFile(f) && f.hasInit())
            reg(Native(Keys.touch(f), f, "touch", null))
        for (i in its) if (i.bad != null || i.g?.bad != null) harvest(g, i)
        for (i in its) if (i.reinit()) {
            val f = i.owner as IrField
            reg(Native("sf:" + Keys.fld(f), f.outerFile(), "sf", f))
            reg(Native("gf:" + Keys.fld(f), f.outerFile(), "gf", f))
        }
        // JVM/Android only: the bytecode inliner cannot take library inline functions that suspend
        // or
        // that have to do with composables in this form, so only the ones the app uses get a thunk
        for (f in surface) if (jvm && f.isInline && (f.isSuspend || f.usesComposables())) continue
        else if (f is IrConstructor) {
            if (
                f.parentAsClass.modality != Modality.ABSTRACT &&
                    f.parentAsClass.modality != Modality.SEALED
            )
                for (mk in masks(f)) reg(Native("new:" + Keys.fn(f) + ms(mk), null, "new", f, mk))
        } else
            for (mk in masks(f)) reg(
                Native(
                    "call:" + Keys.fn(f as IrSimpleFunction) + ms(mk),
                    null,
                    "call",
                    f,
                    mk,
                    suspend = f.isSuspend,
                )
            )
        for (c in SurfaceExt.bridges) reg(
            Native(
                "bridge:|" + Keys.cls(c),
                null,
                "bridge",
                null,
                extra = Pair(null as IrClass?, listOf(c)),
            )
        )
        SurfaceExt.bridges.clear()
        for ((e, v) in zeros) reg(
            Native(
                "zero:" + Keys.ty(e.type) + (if (v != null) "=$v" else ""),
                null,
                "zero",
                e.type,
                extra = e,
            )
        )
        for (c in SurfaceExt.objs) reg(Native("obj:" + Keys.cls(c), null, "obj", c))
        for (e in SurfaceExt.entries) reg(
            Native("entry:" + Keys.cls(e.parentAsClass) + "." + e.name, null, "entry", e)
        )
        for (c in SurfaceExt.types) {
            reg(Native("is:" + Keys.cls(c), null, "is", c))
            // JVM: listOf(a, b) needs an array of the class
            if (jvm && c.kind != ClassKind.OBJECT)
                c.symbol.starProjectedType.let {
                    reg(Native("arr:" + Keys.ty(it), null, "arr", it))
                }
        }
        // protected library members, for patch classes that extend a library class
        if (jvm)
            for (n in g.natives.values.filter { it.kind == "bridge" }) {
                val root = (n.extra as Pair<*, *>).first as IrClass? ?: continue
                for (d in root.protectedLibraryMembers { g.isApp(it) }) {
                    val key = n.key.substringBefore('#')
                    reg(protectedOfBridge(key, n.file, d, false))
                    if (d is IrField && !d.isFinal) reg(protectedOfBridge(key, n.file, d, true))
                }
            }
        SurfaceExt.objs.clear()
        SurfaceExt.entries.clear()
        SurfaceExt.types.clear()
        val h = Hash(g, ::constKey)
        hashes(h, its, txt!!)
        val resOf = resources(m, txt!!)
        val order = LinkedHashMap<String, String>()
        for (f in m.files) if (!skipFile(f))
            order[Keys.touch(f)] = txt!!.line(txt!!.seq(f.declarations))
        for (c in classes) if (
            c.kind == ClassKind.OBJECT && !c.isInsideCode() && c !== host && !skipFile(c.file)
        )
            order[Keys.cls(c)] = txt!!.line(txt!!.seq(c.declarations))
        System.getenv("OVERDUB_SYM")?.let {
            File(it + "-a")
                .writeText(h.text.entries.joinToString("\n") { e -> e.key + "\t" + e.value })
        }
        g.natives.values.removeIf(absent::affects)
        val th = Thunks(pluginContext, g, host.file, jvm)
        val shapes =
            classes
                .filter { !it.isInsideCode() && it !== host && !skipFile(it.file) }
                .associate { Keys.cls(it) to shape(it) }
        val props =
            statProps(classes, m)
                .filter { it.backingField != null }
                .associate { Keys.prop(it) to staticSig(it) }
        val extendable = classes.filter {
            it !== host && it.isExtendable() && !skipFile(it.file)
        }
        val layout = extendable.flatMap { c ->
            listOf("G\t${base(c)}\t${Keys.cls(c)}") +
                c.instanceFields().map { "J\t${fieldSig(it)}\t${fieldKey(it)}" } +
                c.constructors
                    .filter { it.delegation() != null }
                    .map { "K\t${delegationSig(it)}\t${Keys.fn(it)}" }
        }
        val overridable =
            classes
                .filter { !it.isInsideCode() && it !== host && !skipFile(it.file) }
                .flatMap { c ->
                    members(c).map { (f, sig) ->
                        val o = f.allOverridden().filter { !it.isFakeOverride }.map { Keys.fn(it) }
                        (listOf("E", Keys.cls(c), sig, Keys.fn(f)) + o).joinToString("\t")
                    }
                }
        var n = 0
        for (i in its) if (
            i.fn?.isInline != true &&
                !(!jvm &&
                    i.fn?.origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR &&
                    i.fn?.parentClassOrNull?.isValue == true)
        )
            i.id = n++
        val nativeN = g.natives.size
        var hostId = ""
        th.generate(
            g.natives.values.toList(),
            host,
            {
                hostId = sha(th.ids.entries.joinToString() + its.joinToString { it.key + it.id })
                hostId
            },
            n,
        )
        for (i in its) if (i.id >= 0) instrument(pluginContext, th, g, i)
        val bad = its.filter { it.why != null }
        info(
            "release: ${its.size} functions, $n with entry check, ${bad.size} not translatable, ${th.ids.size}/$nativeN thunks, ${th.failed.size} failed, ${th.bridges.size} bridges, host $hostId"
        )
        o["manifest"]?.let { p ->
            File(p).printWriter().use { w ->
                w.println("H\t$hostId")
                w.println("V\t" + toolchain)
                for ((k, v) in th.ids) w.println("N\t$v\t$k")
                for ((k, v) in th.bmIds) w.println("B\t$v\t$k")
                for (i in its) w.println("F\t${i.id}\t${i.hash}\t${i.key}")
                for ((k, v) in shapes) w.println("C\t$v\t$k")
                for (l in layout + overridable) w.println(l)
                for ((k, v) in props) w.println("P\t$v\t$k")
                for ((k, v) in order) w.println("O\t$k\t$v")
                for ((k, v) in resOf) w.println("R\t${v.content}\t$k\t${v.code}")
                for (i in its) if (i.g?.sync == true) w.println("M\t${i.key}")
                if (takesTexts) w.println("T")
                for (i in bad) w.println("X\t${i.key}\t${i.loc} ${i.bad ?: i.g?.bad ?: i.why}")
                for ((k, v) in th.failed) w.println("Y\t$k\t$v")
            }
        }
        if (mode == "force") { // patch that contains every function, for differential tests
            val x = full
            if (o["cls"] != "all" || x == null) force(g, its, its, th, hostId, n)
            else {
                Keys.isInterp = x.g::isInterp
                val l = Link(x.g, { th.ids[it] }, th.bmIds, { !kept(it) })
                l.known = { "call:" + Keys.fn(it) in th.ids }
                l.replaces = true
                val en = x.entries(its.associate { it.key to it.id })
                val bytes = l.write(hostId, o["label"] ?: "full", en)
                if (l.errors.isNotEmpty()) info("full link: " + l.errors.take(8))
                File(o["out"]!!).writeBytes(bytes)
                File(o["out"]!! + ".info")
                    .writeText(
                        "entries=${en.size} of=$n\n" + l.errors.joinToString("\n") + "\n" + l.dump()
                    )
            }
        }
    }

    /** Library functions by name; property getters as "<get-name>". */
    private fun refs(ctx: IrPluginContext): (String, String) -> List<IrSimpleFunction> = { p, n ->
        if (n.startsWith("<get-"))
            ctx.referenceProperties(
                    CallableId(FqName(p), Name.identifier(n.substring(5, n.length - 1)))
                )
                .mapNotNull { it.owner.getter }
        else ctx.referenceFunctions(CallableId(FqName(p), Name.identifier(n))).map { it.owner }
    }

    private fun findGlued(m: IrModuleFragment, host: IrClass) {
        glued.clear()
        glueUses(m, host) { _, d ->
            if (
                d is IrSimpleFunction &&
                    d.isDefaultAccessor() &&
                    d.body != null &&
                    d.parent.let { it is IrFile || (it as? IrClass)?.kind == ClassKind.OBJECT }
            )
                glued.add(d)
        }
    }

    private fun hashes(h: Hash, its: List<Item>, t: Safety) {
        for (i in its) {
            val x = i.g
            i.why = i.bad ?: if (x == null) "not translated" else t.bad(x)
            i.hash = if (i.why == null) h.of(x!!) else "X" + sha(t.text(i.fn ?: i.e))
        }
    }

    /**
     * Full swap: the whole module except the host glue exists only in the patch, with file
     * initializers that run in source order.
     */
    private inner class Full(
        val m: IrModuleFragment,
        classes: List<IrClass>,
        host: IrClass,
        templates: Map<String, IrSimpleFunction>,
        rt: (String) -> IrSimpleFunction,
        jvm: Boolean,
        ctx: IrPluginContext,
        have: ((String) -> Boolean)?,
    ) {
        val own =
            classes
                .filter {
                    !it.isInsideCode() &&
                        it !== host &&
                        !skipFile(it.file) &&
                        !kept(it) &&
                        it.kind != ClassKind.ANNOTATION_CLASS
                }
                .toSet()
        val np =
            m.files
                .filter { !skipFile(it) }
                .flatMap { it.declarations.filterIsInstance<IrProperty>() }
                .filter { it.backingField != null && !it.isConst && !kept(it) }
                .toSet()
        val g =
            Gen(jvm, m, own, np, templates, rt, ctx.irBuiltIns).also { x ->
                x.refs = refs(ctx)
                x.have = have
                x.moved = { d -> !kept(d) }
                x.wholeFile = { f ->
                    f.declarations
                        .filterIsInstance<IrProperty>()
                        .filter { it in np }
                        .takeIf { it.isNotEmpty() }
                }
            }
        val its: List<Item> =
            items(m, host, g).also {
                for (i in it) if (
                    !kept(i.owner) &&
                        !(i.kind == "init" &&
                            (i.owner as IrField).correspondingPropertySymbol?.owner in np)
                )
                    build(g, i)
            }

        init {
            for (c in own) try {
                g.cls(c, emptyMap())
                if (c.kind == ClassKind.OBJECT) g.objStatic(c)
                for (k in c.constructors) g.ctorFn(k, emptyMap(), Unit)
                g.drain()
            } catch (e: Exception) {
                try {
                    g.drain()
                } catch (e2: Exception) {}
            }
        }

        val errs = ArrayList<String>()

        /**
         * Native function id to its replacement. Methods of objects ignore the native object and
         * use the one of the patch.
         */
        fun entries(ids: Map<String, Int>): List<Pair<Int, GFn>> {
            val r = ArrayList<Pair<Int, GFn>>()
            for (i in its) if (
                i.kind == "fn" && !kept(i.owner) && i.fn?.isInline != true && "'" !in i.key
            ) {
                val id = ids[i.key]?.takeIf { it >= 0 } ?: continue
                val x = i.g
                if (x == null) errs.add("${i.loc}: ${i.key}: ${i.bad}") else r.add(id to x)
            }
            for (c in own) if (c.kind == ClassKind.OBJECT)
                for (f in
                    c.declarations.flatMap { d ->
                        when (d) {
                            is IrSimpleFunction -> listOf(d)
                            is IrProperty -> listOfNotNull(d.getter, d.setter)
                            else -> emptyList()
                        }
                    }) {
                    if (f.isFakeOverride || f.body == null) continue
                    val k = Keys.cls(c)
                    val key = Keys.fn(f).replace("$k.", k.removeSuffix("'") + ".")
                    if ("'" in key) continue
                    val id = ids[key]?.takeIf { it >= 0 } ?: continue
                    r.add(id to g.forwarder(c, f))
                }
            // the glue may still create the native object: its init blocks belong to the old
            // version and must not run
            val names =
                own.filter { it.kind == ClassKind.OBJECT }
                    .map { Keys.cls(it).removeSuffix("'") }
                    .toSet()
            for ((k, id) in ids) if (
                id >= 0 &&
                    k.startsWith("init#") &&
                    k.removePrefix("init#").substringBeforeLast('.') in names
            )
                r.add(
                    id to
                        GFn("nothing", listOf(0), 0, false).also {
                            it.nregs = 1
                            it.add(at.quickme.overdub.Op.RTU)
                            it.code = it.code.copyOf(it.n)
                        }
                )
            g.drain()
            return r
        }
    }

    private fun force(
        g: Gen,
        its: List<Item>,
        all: List<Item>,
        th: Thunks,
        hostId: String,
        n: Int,
    ) {
        val prob = HashMap<Any, String?>()
        fun p(f: GFn): String? {
            if (f in prob) return prob[f]
            prob[f] = null
            f.bad?.let {
                prob[f] = it
                return it
            }
            if (f.n == 0) return "empty ${f.name}".also { prob[f] = it }
            fun pc(c: GCls): String? {
                if (c in prob) return prob[c]
                prob[c] = null
                for (x in c.methods.values + c.bridge.values) p(x)?.let {
                    prob[c] = it
                    return it
                }
                c.sup?.let { s ->
                    pc(s)?.let {
                        prob[c] = it
                        return it
                    }
                }
                return null
            }
            for (x in f.fixes) {
                val r =
                    when (x.kind) {
                        'N' ->
                            if (x.v !in th.ids) "thunk failed: ${x.v} ${th.failed[x.v]}" else null
                        'I' -> p(x.v as GFn)
                        'C' -> pc(x.v as GCls)
                        'V' -> p((x.v as GStatic).init!!)
                        'F' -> {
                            val t = x.v as IrFunction
                            if (t.isInline) {
                                try {
                                    val q = g.function(t)
                                    g.drain()
                                    p(q)
                                } catch (e: Unsupported) {
                                    e.message
                                }
                            } else if ("call:" + Keys.fn(t) in th.ids) null
                            else {
                                val it2 = its.firstOrNull { it.fn === t }
                                if (it2 == null)
                                    "no thunk ${Keys.fn(t)} ${th.failed["call:" + Keys.fn(t)] ?: ""}"
                                else it2.bad ?: it2.g?.let { q -> p(q) }
                            }
                        }
                        else -> null
                    }
                if (r != null) {
                    prob[f] = r
                    return r
                }
            }
            return null
        }
        repeat(3) {
            val old = prob.filterValues { it != null }
            prob.clear()
            prob.putAll(old)
            for (i in its) i.g?.let { p(it) }
        }
        // callers and fields that stay native expect the native anonymous object
        for (i in its) if (anon(i.fn?.returnType ?: (i.owner as? IrField)?.type ?: continue))
            i.bad = i.bad ?: "is an anonymous object without a declared type"
        val good = its.filter {
            it.id >= 0 && it.g != null && it.bad == null && prob[it.g!!] == null
        }
        val set = good.mapNotNull { it.fn }.toSet()
        val l = Link(g, { th.ids[it] }, th.bmIds, { it in set })
        l.known = { "call:" + Keys.fn(it) in th.ids }
        val bytes = l.write(hostId, o["label"] ?: "force", good.map { it.id to it.g!! })
        if (l.errors.isNotEmpty()) info("force link: " + l.errors.take(5))
        File(o["out"]!!).writeBytes(bytes)
        File(o["out"]!! + ".info")
            .writeText(
                "good=${good.size} of=$n\n" +
                    its.filter { it.id >= 0 && it !in good }
                        .joinToString("\n") {
                            "NOT ${it.key}: ${it.bad ?: it.g?.let { g -> prob[g] }}"
                        } +
                    "\n" +
                    l.dump()
            )
    }

    /**
     * A function that cannot be translated today may be fixed by a patch tomorrow: keep the library
     * calls it uses reachable.
     */
    private fun harvest(g: Gen, i: Item) {
        val el: IrElement = i.fn ?: i.e ?: return
        el.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitCall(expression: IrCall) {
                    super.visitCall(expression)
                    val f = expression.symbol.owner.real()
                    if (
                        g.isApp(f) ||
                            f.typeParameters.any { it.isReified } ||
                            f.hasAnnotation(FqName("kotlinx.cinterop.internal.CCall")) &&
                                f.parameters.any { it.varargElementType != null }
                    )
                        return
                    val p = (f.parent as? IrPackageFragment)?.packageFqName?.asString()
                    if (
                        p == "kotlin.internal.ir" ||
                            p == "kotlinx.cinterop" ||
                            f.parentClassOrNull
                                ?.kotlinFqName
                                ?.asString()
                                ?.startsWith("kotlin.Function") == true
                    )
                        return
                    var m = 0L
                    for (k in f.parameters.indices) if (expression.arguments.getOrNull(k) == null)
                        m = m or (1L shl k)
                    val consts =
                        if (g.jvm && f.isInline)
                            f.parameters.indices
                                .filter {
                                    f.parameters[it].origin ==
                                        IrDeclarationOrigin.MASK_FOR_DEFAULT_FUNCTION
                                }
                                .associateWith {
                                    ((expression.arguments.getOrNull(it) as? IrConst)?.value
                                        as? Int) ?: return
                                }
                        else emptyMap()
                    g.native(
                        Native(
                            "call:" +
                                Keys.fn(f) +
                                ms(m) +
                                (if (consts.isEmpty()) ""
                                else
                                    consts.entries.joinToString("", "#") {
                                        "${it.key}=${it.value};"
                                    }),
                            null,
                            "call",
                            f,
                            m,
                            suspend = f.isSuspend,
                            extra = consts,
                        )
                    )
                }
            }
        )
    }

    private fun ms(m: Long) = if (m == 0L) "" else "-" + m.toString(16)

    /**
     * Which combinations of omitted default arguments get a thunk for library functions the app did
     * not call.
     */
    private fun masks(f: IrFunction): List<Long> {
        if (f.parameters.any { it.name.asString() == "\$composer" }) return listOf(0L)
        val opt =
            f.parameters.indices.filter {
                f.parameters[it].defaultValue != null || f.parameters[it].varargElementType != null
            }
        if (opt.isEmpty()) return listOf(0L)
        val r = LinkedHashSet<Long>()
        r.add(0L)
        if (opt.size <= (if (f.hasDefaultsInProperties()) 4 else 6)) {
            for (x in 0 until (1 shl opt.size)) r.add(
                opt.indices
                    .filter { x and (1 shl it) != 0 }
                    .fold(0L) { a, i -> a or (1L shl opt[i]) }
            )
        } else {
            val all = opt.fold(0L) { a, i -> a or (1L shl i) }
            r.add(all)
            for (i in opt) {
                r.add(all and (1L shl i).inv())
            }
            var s = 0L
            for (i in opt.reversed()) {
                s = s or (1L shl i)
                r.add(s)
            }
            if (opt.size <= 20 && !f.hasDefaultsInProperties())
                for (i in opt) for (j in opt) r.add(all and (1L shl i or (1L shl j)).inv())
        }
        return r.toList()
    }

    private fun build(g: Gen, i: Item) {
        try {
            i.g =
                if (i.fn != null) g.function(i.fn)
                else if (i.kind == "ctor") g.ctorInit(i.owner as IrConstructor)
                else
                    g.initFn(
                        i.key,
                        i.owner,
                        i.e!!,
                        i.params,
                        if (i.kind == "init") kindOf((i.e as IrExpression).type) else 0,
                    )
            g.drain()
        } catch (e: Unsupported) {
            i.bad = e.message
            try {
                g.drain()
            } catch (_: Unsupported) {}
        } catch (e: Exception) {
            i.bad = "internal: $e " + e.stackTrace.take(6)
            try {
                g.drain()
            } catch (_: Exception) {}
        }
    }

    /** `overdubOn && overdubCheck(id)`: without a patch this is one load and one branch. */
    private fun IrBuilderWithScope.guard(
        ctx: IrPluginContext,
        on: IrSimpleFunction,
        c: IrExpression,
    ): IrExpression = irIfThenElse(ctx.irBuiltIns.booleanType, irCall(on), c, irFalse())

    private fun instrument(ctx: IrPluginContext, th: Thunks, g: Gen, i: Item) {
        val on =
            ctx.referenceProperties(
                    CallableId(FqName("at.quickme.overdub"), Name.identifier("overdubOn"))
                )
                .single()
                .owner
                .getter!!
        val chk = th.rt("overdubCheck")
        val call = th.rt("overdubCall")
        val callS = th.rt("overdubCallS")
        val f = i.fn
        if (f != null) {
            val bl = DeclarationIrBuilder(ctx, f.symbol, f.startOffset, f.startOffset)
            val b = f.body!!
            val stm =
                with(bl) {
                    val c = irCall(if (f.isSusp) callS else call)
                    c.arguments[0] = irInt(i.id)
                    c.arguments[1] =
                        irVararg(ctx.irBuiltIns.anyNType, f.parameters.map { irGet(it) })
                    irIfThen(
                        ctx.irBuiltIns.unitType,
                        guard(ctx, on, irCall(chk).also { it.arguments[0] = irInt(i.id) }),
                        if (f.returnType.isUnit())
                            irBlock {
                                +c
                                +irReturn(irUnit())
                            }
                        else if (f.returnType.isNothing()) irBlock { +c }
                        else irReturn(castTo(c, f.returnType)),
                    )
                }
            if (b is IrBlockBody) b.statements.add(0, stm)
            else if (b is IrExpressionBody)
                f.body = bl.irBlockBody {
                    +stm
                    +irReturn(b.expression)
                }
            return
        }
        fun run(sym: IrSymbol, t: IrType) =
            with(DeclarationIrBuilder(ctx, sym)) {
                irCall(call).also { c ->
                    c.arguments[0] = irInt(i.id)
                    val self = i.owner.parentClassOrNull?.takeIf { g.loadsItself(it) }?.thisReceiver
                    c.arguments[1] =
                        irVararg(
                            ctx.irBuiltIns.anyNType,
                            i.params.map { if (it === self) irNull() else irGet(it) },
                        )
                } to guard(ctx, on, irCall(chk).also { it.arguments[0] = irInt(i.id) })
            }
        if (i.kind == "ctor") {
            val ct = i.owner as IrConstructor
            val st = (ct.body as IrBlockBody).statements
            // the rest has to stay at the top level, inner classes are recognized by it
            with(DeclarationIrBuilder(ctx, ct.symbol)) {
                val (c, k) = run(ct.symbol, ctx.irBuiltIns.unitType)
                st.add(
                    st.indexOf(ct.delegation()!!) + 1,
                    irIfThen(
                        ctx.irBuiltIns.unitType,
                        k,
                        irBlock {
                            +c
                            +irReturn(irUnit())
                        },
                    ),
                )
            }
        } else if (i.kind == "init") {
            val fl = i.owner as IrField
            val old = fl.initializer!!.expression
            with(DeclarationIrBuilder(ctx, fl.symbol)) {
                val (c, k) = run(fl.symbol, old.type)
                fl.initializer = irExprBody(irIfThenElse(fl.type, k, castTo(c, fl.type), old))
            }
        } else {
            val an = i.owner as IrAnonymousInitializer
            val body = an.body
            with(DeclarationIrBuilder(ctx, an.symbol)) {
                val (c, k) = run(an.symbol, ctx.irBuiltIns.unitType)
                val olds = body.statements.toList()
                body.statements.clear()
                body.statements.add(
                    irIfThenElse(
                        ctx.irBuiltIns.unitType,
                        k,
                        irBlock(resultType = ctx.irBuiltIns.unitType) {
                            +c
                            +irUnit()
                        },
                        irBlock(resultType = ctx.irBuiltIns.unitType) { olds.forEach { +it } },
                    )
                )
            }
        }
    }

    /**
     * Function hashes come from generated bytecode, so app and patch need the same compiler (the
     * Compose compiler has the same version) and the same Overdub plugin.
     */
    private val toolchain by lazy {
        "kotlin " +
            org.jetbrains.kotlin.config.KotlinCompilerVersion.VERSION +
            "\tplugin " +
            (try {
                java.security.MessageDigest.getInstance("SHA-256")
                    .digest(
                        File(
                                OverdubRegistrar::class
                                    .java
                                    .protectionDomain
                                    .codeSource
                                    .location
                                    .toURI()
                            )
                            .readBytes()
                    )
                    .take(8)
                    .joinToString("") { "%02x".format(it) }
            } catch (e: Exception) {
                "unknown"
            })
    }

    private fun patch(
        m: IrModuleFragment,
        classes: List<IrClass>,
        host: IrClass,
        templates: List<IrSimpleFunction>,
        rt: (String) -> IrSimpleFunction,
        jvm: Boolean,
        pluginContext: IrPluginContext,
    ) {
        val resOf = HashMap<String, Pair<String, String>>()
        val ids = HashMap<String, Int>()
        val bm = HashMap<String, Int>()
        val fns = HashMap<String, Pair<Int, String>>()
        val shapes = HashMap<String, String>()
        val props = HashMap<String, String>()
        val order = HashMap<String, List<String>>()
        val sync = HashSet<String>()
        val bases = HashMap<String, String>()
        val fields = HashMap<String, String>()
        val delegations = HashMap<String, String>()
        val olds = HashMap<String, HashMap<String, Member>>()
        var takesTexts = false
        var hostId = ""
        var built = ""
        for (l in File(o["manifest"]!!).readLines()) {
            val p = l.split('\t')
            when (p[0]) {
                "H" -> hostId = p[1]
                "N" -> ids[p[2]] = p[1].toInt()
                "B" -> bm[p[2]] = p[1].toInt()
                "F" -> fns[p[3]] = p[1].toInt() to p[2]
                "C" -> shapes[p[2]] = p[1]
                "P" -> props[p[2]] = p[1]
                "R" -> resOf[p[2]] = p[1] to p[3]
                "M" -> sync.add(p[1])
                "G" -> bases[p[2]] = p[1]
                "E" -> olds.getOrPut(p[1]) { HashMap() }[p[3]] = Member(p[2], p.drop(4))
                "J" -> fields[p[2]] = p[1]
                "K" -> delegations[p[2]] = p[1]
                "O" -> order[p[1]] = p[2].split(';').filter { it.isNotEmpty() }
                "T" -> takesTexts = true
                "V" -> built = p.drop(1).joinToString("\t")
            }
        }
        if (built != "" && built != toolchain) {
            File(o["out"]!!).delete()
            log.report(
                CompilerMessageSeverity.ERROR,
                "[overdub] patch refused: the installed app was built with another toolchain. App: ${built.replace('\t', ' ')}, now: ${toolchain.replace('\t', ' ')}",
            )
            return
        }
        val tm = HashMap<String, IrSimpleFunction>()
        fun gen(a: Set<IrClass>, b: Set<IrProperty>) =
            Gen(jvm, m, a, b, tm, rt, pluginContext.irBuiltIns).also {
                it.refs = refs(pluginContext)
            }
        gen(emptySet(), emptySet()).let { x -> for (t in templates) tm[x.tkey(t)] = t }
        fun refuse(errs: Collection<String>) {
            File(o["out"]!!).delete()
            log.report(
                CompilerMessageSeverity.ERROR,
                "[overdub] patch refused:\n" + errs.joinToString("\n"),
            )
        }
        findGlued(m, host)
        // The code of a resource points into files of the installed app. A patch can carry texts,
        // but
        // no other files.
        val resources = resources(m, Safety(gen(emptySet(), emptySet()), ::constKey))
        val full = o["full"] == "1"
        val files =
            o["resources"]?.takeIf { takesTexts }?.let { TextFiles(File(it), pluginContext) }
        val (carried, stuck) =
            resources
                .filter { (k, v) ->
                    if (full) resOf[k]?.second != v.code else resOf[k]?.first != v.content
                }
                .values
                .partition { it.isText && files?.carry(it.items, it.hash) == true }
        stuck
            .groupBy { it.path }
            .map { (f, l) ->
                val n =
                    l.take(3).joinToString { it.p.name.asString() } +
                        if (l.size > 3) " and ${l.size - 3} more" else ""
                "resource ${if (f.isEmpty()) "" else "file $f "}changed or is new ($n; ${loc(l[0].p)}). This patch cannot carry it, and the installed app would read its old file: undo the change of the resource or ship it with the next store build"
            }
            .let { if (it.isNotEmpty()) return refuse(it) }
        if (full) {
            val x = Full(m, classes, host, tm, rt, jvm, pluginContext) { it in ids }
            val en = x.entries(fns.mapValues { it.value.first })
            val errs = LinkedHashSet(x.errs)
            val byId = en.map { it.first }.toSet()
            // the glue stays as installed, so what it uses must lead into the patch, and an edit in
            // it cannot be part of the patch
            glueUses(m, host) { at, d ->
                when (d) {
                    is IrClass ->
                        errs.add(
                            "${loc(at)}: host glue uses ${d.name}, which a full patch replaces: keep that class or do not use it here"
                        )
                    is IrSimpleFunction ->
                        if (
                            (d.parent as? IrClass)?.kind.let {
                                it != null && it != ClassKind.OBJECT
                            }
                        )
                            errs.add(
                                "${loc(at)}: host glue calls ${d.name} of ${(d.parent as IrClass).name}, which a full patch replaces"
                            )
                        else {
                            val k = (d.parent as? IrClass)?.let { Keys.cls(it) }
                            val key =
                                if (k == null) Keys.fn(d)
                                else Keys.fn(d).replace("$k.", k.removeSuffix("'") + ".")
                            if (!d.isInline && !d.isConstGetter() && fns[key]?.first !in byId)
                                errs.add(
                                    "${loc(at)}: host glue uses ${d.name}, which has no entry in the installed app"
                                )
                        }
                    else -> {}
                }
            }
            val g0 = gen(emptySet(), emptySet())
            val t0 = Safety(g0, ::constKey)
            val i0 = items(m, host, g0).filter { kept(it.owner) }
            for (i in i0) build(g0, i)
            hashes(Hash(g0, ::constKey), i0, t0)
            for (i in i0) if (fns[i.key]?.second != i.hash && i.fn?.isInline != true)
                errs.add(
                    "${i.loc}: ${i.key} is host glue and was changed or added; a full patch does not contain the glue"
                )
            Keys.isInterp = x.g::isInterp
            val l = Link(x.g, { ids[it] }, bm, { !kept(it) })
            l.known = { "call:" + Keys.fn(it) in ids }
            l.debugNames = o["names"] != "false"
            l.replaces = true
            l.texts = files?.texts?.values.orEmpty()
            val lc = java.util.IdentityHashMap<GFn, String>()
            for (i in x.its) i.g?.let { lc[it] = i.loc + ": " }
            l.where = { lc[it] ?: "" }
            val bytes = l.write(hostId, o["label"] ?: "patch", en)
            errs.addAll(l.errors)
            val rep =
                "full swap: ${en.size} entries, ${x.own.size} classes, ${x.np.size} static properties, functions in patch ${l.fns.size}, bytes ${bytes.size}\n" +
                    errs.joinToString("") { "  REFUSED $it\n" }
            o["report"]?.let { File(it).writeText(rep + l.dump()) }
            if (errs.isNotEmpty()) refuse(errs)
            else {
                File(o["out"]!!).writeBytes(bytes)
                info("patch: $rep")
            }
            return
        }

        // A class whose fields or constructors changed is extended. If more changed, an interpreted
        // class replaces it, together with everything that mentions it.
        val interp = HashSet<IrClass>()
        val extended = LinkedHashMap<IrClass, Extended>()
        val own = classes.filter { !it.isInsideCode() && it !== host && !skipFile(it.file) }
        fun isOwn(d: IrDeclaration) = d.outerFile()?.module === m
        val errs = LinkedHashSet<String>()
        val notes = LinkedHashSet<String>()
        val s0 = Safety(gen(emptySet(), emptySet()), ::constKey)
        txt = s0
        val plain = own.associateWith { Keys.cls(it) }
        Keys.isInterp = { it in interp || (it.isInsideCode() && it.outerFile()?.module === m) }
        // a new value is computed when it is first read; where that is not the same as a start of
        // the new version, an object is replaced as a whole and a file is refused
        val anonNp = LinkedHashSet<IrProperty>()
        lateinit var g: Gen
        lateinit var its: List<Item>
        lateinit var np: Set<IrProperty>
        lateinit var t: Safety
        val changed = ArrayList<Item>()
        val fresh = ArrayList<Item>()
        // these have the content that the installed app knows
        val accessors = resources.values.mapTo(HashSet()) { it.p } - carried.map { it.p }.toSet()
        fun ofResource(i: Item): Boolean {
            var d: IrDeclaration = i.owner
            while (true) {
                val p =
                    d as? IrProperty
                        ?: (d as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
                        ?: (d as? IrField)?.correspondingPropertySymbol?.owner
                if (p != null && p in accessors) return true
                d = d.parent as? IrDeclaration ?: return false
            }
        }
        fun staticProp(i: Item) =
            (i.owner as? IrField)?.correspondingPropertySymbol?.owner?.takeIf {
                i.kind == "init" &&
                    (i.owner.parent is IrFile ||
                        i.owner.parentClassOrNull?.kind == ClassKind.OBJECT)
            }
        // classes with a constructor that cannot be translated
        val stubborn = HashSet<IrClass>()
        fun extend(c: IrClass): Extended? {
            if (c in stubborn || bases[plain[c]!!] != base(c)) return null
            val fs = c.instanceFields()
            // the native getter of a lateinit property checks the field, others do not
            fun type(sig: String) = sig.substringBefore('=')
            if (fs.any { f -> fields[fieldKey(f)]?.let { type(it) != type(fieldSig(f)) } == true })
                return null
            val (entered, others) =
                c.constructors
                    .filter { it.delegation() != null }
                    .partition { delegations[Keys.fn(it)] == delegationSig(it) }
            if (
                others.isNotEmpty() &&
                    (c.modality != Modality.FINAL ||
                        c.isInner ||
                        others.any { k -> k.creation(::isOwn)?.let { it.key !in ids } == true })
            )
                return null
            return Extended(c, fs.filter { fieldKey(it) !in fields }, entered.toSet())
        }
        val oldKeys = olds.values.flatMapTo(HashSet()) { it.keys }
        val newMembers = LinkedHashSet<IrSimpleFunction>()
        /** Whether the patch can call the changed overridable members itself. */
        fun fits(c: IrClass, newKeys: Set<String>): Boolean {
            val old = olds[plain[c]!!].orEmpty()
            val now = members(c).entries.associate { Keys.fn(it.key) to it }
            if (old.keys == now.keys && old.all { now[it.key]!!.value == it.value.sig }) return true
            // native code creates the objects of a functional interface from lambdas
            if (
                c.kind !in listOf(ClassKind.CLASS, ClassKind.INTERFACE, ClassKind.OBJECT) || c.isFun
            )
                return false
            for ((k, e) in now) {
                val o = old[k]
                val f = e.key
                if (o != null) {
                    if (o.sig != e.value) return false
                } else if (
                    k in fns ||
                        "call:$k" in ids ||
                        f.allOverridden().any { !it.isFakeOverride && it !in newMembers }
                )
                    return false
            }
            return old.all { (k, o) ->
                k in now || o.overrides.all { it in oldKeys && it !in newKeys }
            }
        }
        for (c in own) if (plain[c]!! !in shapes) interp.add(c)
        while (true) {
            var ch = true
            while (ch) {
                ch = false
                extended.clear()
                newMembers.clear()
                val newKeys = HashSet<String>()
                for (c in own) if (c !in interp && plain[c]!! in shapes)
                    for (f in members(c).keys) Keys.fn(f).let {
                        newKeys.add(it)
                        if (it !in olds[plain[c]!!].orEmpty()) newMembers.add(f)
                    }
                for (c in own) if (c !in interp) {
                    if (
                        (c.parent as? IrClass)?.let {
                            it in interp && it.kind != ClassKind.OBJECT
                        } != true && plain[c]!! in shapes && fits(c, newKeys)
                    ) {
                        if (shapes[plain[c]!!] == shape(c)) continue
                        extend(c)?.let { extended[c] = it } ?: Unit
                        if (c in extended) continue
                    }
                    interp.add(c)
                    ch = true
                }
            }
            kept.clear()
            for (x in extended.values) for (f in x.c.instanceFields() - x.added.toSet()) f
                .correspondingPropertySymbol
                ?.owner
                ?.let { kept[it] = fields[fieldKey(f)]!! }
            np =
                statProps(classes, m)
                    .filter {
                        it.backingField != null &&
                            it.parentClassOrNull !in interp &&
                            it !in accessors &&
                            // Compose: whether it can compare objects of a class with equals. The
                            // installed app keeps its answer.
                            !(it.name.asString().endsWith("\$stableprop") &&
                                Keys.prop(it) in props) &&
                            (it in anonNp || props[Keys.prop(it)] != staticSig(it))
                    }
                    .toSet()
            var again = false
            for (c in own) if (c.kind == ClassKind.OBJECT && c !in interp)
                order[plain[c]!!]?.let { old ->
                    for ((_, w) in s0.initDiff(old, s0.seq(c.declarations)) { it.prop in np }) {
                        again = interp.add(c) || again
                        notes.add("object ${c.name} is replaced: $w")
                    }
                }
            if (again) continue
            g = gen(interp, np)
            g.offered = { it in ids }
            g.extended = extended.toMap()
            g.newMembers = newMembers.toSet()
            val inherited = HashMap<IrSimpleFunction, ArrayList<Pair<IrClass, IrSimpleFunction>>>()
            if (newMembers.isNotEmpty())
                for (c in own) if (c !in interp)
                    for (d in c.declarations) for (f in
                        when (d) {
                            is IrProperty -> listOfNotNull(d.getter, d.setter)
                            is IrSimpleFunction -> listOf(d)
                            else -> emptyList()
                        }) if (f.isFakeOverride && f.real().modality != Modality.ABSTRACT)
                        for (o in f.allOverridden()) if (o in newMembers && f.real() !in newMembers)
                            inherited.getOrPut(o) { ArrayList() }.add(c to f.real())
            g.inherited = inherited
            g.have = { it in ids }
            t = Safety(g, ::constKey)
            its =
                items(m, host, g) { Keys.fn(it) in fns }
                    .filter { i ->
                        val x = (i.owner.parent as? IrClass)?.let { extended[it] }
                        when (i.kind) {
                            "ctor" -> x != null && i.owner in x.entered
                            // the constructor runs them
                            "init",
                            "anon" -> x == null || i.params.isEmpty()
                            else -> true
                        }
                    }
            for (i in its) build(g, i)
            val h = Hash(g, ::constKey)
            hashes(h, its, t)
            changed.clear()
            fresh.clear()
            for (i in its) {
                if (ofResource(i)) continue
                val old = fns[i.key]
                if (old == null) {
                    fresh.add(i)
                    continue
                }
                if (old.second == i.hash || i.fn?.isInline == true || staticProp(i) in np) continue
                i.id = old.first
                changed.add(i)
            }
            System.getenv("OVERDUB_SYM")?.let {
                File(it + "-b")
                    .writeText(h.text.entries.joinToString("\n") { e -> e.key + "\t" + e.value })
            }
            // the type of a private member can be an anonymous object: if that object changes,
            // everything that uses the member has to use the new one
            for (i in changed) if (i.kind == "init" && anon((i.owner as IrField).type)) {
                val p = staticProp(i)
                if (p != null) again = anonNp.add(p) || again
                else i.owner.parentClassOrNull?.let { again = interp.add(it) || again }
            }
            for (i in changed) if (i.kind == "ctor" && i.why != null)
                again = stubborn.add(i.owner.parent as IrClass) || again
            for (x in extended.values) for (k in x.c.constructors) if (
                k !in x.entered && k.delegation() != null
            ) {
                val f = g.create(k)
                g.drain()
                if (t.bad(f) != null) again = stubborn.add(x.c) || again
            }
            if (!again) break
            Keys.isInterp = g::isInterp
        }
        // the generated files hold 100 texts each, so one text less moves others to another file
        val generated = resources.values.mapTo(HashSet()) { it.p }
        fun onlyResources(f: IrFile) =
            f.declarations.filterIsInstance<IrProperty>().all { it.isConst || it in generated }
        for (f in m.files) if (!skipFile(f) && !onlyResources(f))
            for ((d, w) in
                s0.initDiff(order[Keys.touch(f)].orEmpty(), s0.seq(f.declarations)) {
                    it.prop in np
                }) errs.add(
                "${if (d == null) f.fileEntry.name.substringAfterLast('/') else loc(d)}: $w. A patch cannot repeat the start of a file: use `by lazy { … }`, a function, or a full patch"
            )
        for (i in changed) if (i.fn != null && anon(i.fn.returnType))
            errs.add(
                "${i.loc}: ${i.fn.name} returns an anonymous object without a declared type; declare its return type, then it can be changed"
            )
        for (p in anonNp) t.effect(p.backingField!!.initializer!!.expression).impure?.let {
            errs.add(
                "${loc(p)}: ${p.name} is an anonymous object without a declared type, and its start value depends on when it is computed ($it); declare its type"
            )
        }
        fun add(i: Item): Boolean {
            val old = fns[i.key] ?: return false
            if (i in changed || i.fn?.isInline == true || staticProp(i) in np) return false
            i.id = old.first
            changed.add(i)
            return true
        }
        // `x::class` in unchanged native code would show the bridge class of an object that exists
        // only in the patch
        val named = interp.toList()
        if (named.isNotEmpty())
            for (i in its) {
                var hit = false
                (i.fn ?: i.e)!!.acceptVoid(
                    object : IrVisitorVoid() {
                        override fun visitElement(element: IrElement) {
                            element.acceptChildrenVoid(this)
                        }

                        override fun visitGetClass(expression: IrGetClass) {
                            val c = expression.argument.type.classOrNull?.owner
                            if (c == null || c.isAny() || named.any { it.isSubclassOf(c) })
                                hit = true
                            super.visitGetClass(expression)
                        }
                    }
                )
                if (hit) add(i)
            }
        // static values computed from a changed one, so that they follow in a running app; at a
        // start they are computed again anyway
        val fresher = HashSet<IrProperty>(np)
        changed.forEach { i -> staticProp(i)?.let { fresher.add(it) } }
        var more = true
        while (more) {
            more = false
            for (i in its) {
                val p = staticProp(i) ?: continue
                if (p in fresher || !i.reinit()) continue
                val e = t.effect(i.e!!)
                if (e.reads.any { it in fresher }) {
                    if (e.impure != null) {
                        notes.add(
                            "${p.name} was computed from a changed value and keeps its old value in a running app (${e.impure})"
                        )
                        continue
                    }
                    if (i.why == null && add(i)) {
                        fresher.add(p)
                        more = true
                    }
                }
            }
        }
        o["also"]?.let { r ->
            val re = Regex(r)
            for (i in its) if (i.g != null && re.containsMatchIn(i.key)) add(i)
        } // benchmark: unchanged functions that shall run interpreted
        changed.sortBy { its.indexOf(it) }
        // nothing may be left out: every difference has to be in the patch, or the patch is refused
        for (i in changed) if (i.key in sync && i.g?.sync == false)
            errs.add(
                "${i.loc}: ${i.key} is no longer @Synchronized, but the installed app would still lock around it"
            )
        for (i in changed) if (i.why != null)
            errs.add(
                "${i.loc}: ${i.key} changed or uses something that changed, but cannot be translated: ${i.why}"
            )
        else if (i.id < 0)
            errs.add("${i.loc}: ${i.key} changed, but the installed app has no entry for it")
        val keys = its.mapTo(HashSet()) { it.key }
        val alive =
            own.filter { it !in interp && it !in extended && it.kind != ClassKind.OBJECT }
                .associateBy { Keys.cls(it) }
        for ((k, v) in fns) if (v.first >= 0 && k !in keys && k.startsWith("init"))
            alive[k.substringAfter(k[4]).substringBeforeLast('.')]?.let {
                errs.add("${loc(it)}: the initializer $k is gone, but its class was not replaced")
            }
        val replaced = interp.filter { c -> shapes.containsKey(Keys.cls(c).dropLast(1)) }
        // A property that got its own getter or setter: the installed app has only the default one,
        // which nobody can enter. All callers changed, too, and call the new one directly.
        val direct =
            fresh
                .mapNotNull { it.fn as? IrSimpleFunction }
                .filter { it.correspondingPropertySymbol != null }
        val set = (changed.mapNotNull { it.fn } + direct).toSet()
        val l = Link(g, { ids[it] }, bm, { it in set })
        l.known = { "call:" + Keys.fn(it) in ids }
        l.debugNames = o["names"] != "false"
        l.replaces = replaced.isNotEmpty() || extended.values.any { it.added.isNotEmpty() }
        l.texts = files?.texts?.values.orEmpty()
        val lc = java.util.IdentityHashMap<GFn, String>()
        for (i in changed) i.g?.let { lc[it] = i.loc + ": " }
        l.where = { lc[it] ?: "" }
        for (i in changed) if (
            i.kind == "init" &&
                (i.params.isEmpty() || i.owner.parentClassOrNull?.kind == ClassKind.OBJECT)
        ) {
            val f = i.owner as IrField
            val sf = ids["sf:" + Keys.fld(f)]
            if (i.reinit() && sf != null)
                l.reinit.add(Triple(i.id, sf, ids["gf:" + Keys.fld(f)] ?: -1))
            else
                notes.add(
                    "${i.key} keeps its current value in a running app, the new initial value counts from the next start"
                )
        }
        val bytes =
            l.write(
                hostId,
                o["label"] ?: "patch",
                changed
                    .filter { it.g != null && it.bad == null && it.id >= 0 }
                    .map { it.id to it.g!! },
            )
        errs.addAll(l.errors)
        val rep =
            StringBuilder(
                "changed ${changed.size}, new ${fresh.size}, extended classes ${extended.size}, replaced classes ${replaced.size}, new classes ${interp.size - replaced.size}, new/changed static properties ${np.size}, functions in patch ${l.fns.size}, bytes ${bytes.size}\n"
            )
        for (i in changed) rep.append("  ~ ${i.key}\n")
        for (i in fresh) rep.append("  + ${i.key}\n")
        for (x in extended.values) rep.append(
            "  extended class ${x.c.name}" + x.added.joinToString("") { " +" + it.name } + "\n"
        )
        for (f in newMembers) rep.append("  new member ${Keys.fn(f)}\n")
        for (c in replaced) rep.append("  replaced class ${c.name}\n")
        for ((k, v) in fns) if (
            v.first >= 0 && k !in keys && !k.startsWith("init") && !k.startsWith("ctor:")
        )
            rep.append("  - $k\n")
        for (x in carried) rep.append("  text ${x.p.name}\n")
        for (x in notes) rep.append("  note: $x\n")
        for (e in errs) rep.append("  REFUSED $e\n")
        o["report"]?.let { File(it).writeText(rep.toString() + l.dump()) }
        if (errs.isNotEmpty()) {
            refuse(errs)
            return
        }
        File(o["out"]!!).writeBytes(bytes)
        info("patch: " + rep)
    }

    private fun IrSimpleFunction.isConstGetter() =
        isDefaultAccessor() && correspondingPropertySymbol?.owner?.isConst == true

    private fun anon(t: IrType): Boolean =
        t is IrSimpleType &&
            ((t.classifier as? IrClassSymbol)?.owner?.isInsideCode() == true ||
                t.arguments.any { (it as? IrTypeProjection)?.let { p -> anon(p.type) } == true })
}

class SurfaceExt(val o: Map<String, String>) : IrGenerationExtension {
    companion object {
        val plain = ArrayList<IrFunction>()
        val names = HashSet<String>()
        val objs = ArrayList<IrClass>()
        val entries = ArrayList<IrEnumEntry>()
        val types = ArrayList<IrClass>()
        val bridges = ArrayList<IrClass>()
    }

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val f = File(o["surface"] ?: return)
        if (!f.exists()) return
        val hf =
            moduleFragment.files.firstOrNull { x ->
                x.declarations.any { it is IrClass && it.kotlinFqName.asString() == o["host"] }
            } ?: return
        plain.clear()
        names.clear()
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
            if (
                !ok(x) ||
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
                names.add(x.name.asString())
            } else plain.add(x)
        }
        fun cls(c: IrClass) {
            if (
                c.visibility != DescriptorVisibilities.PUBLIC ||
                    c.kind == ClassKind.ANNOTATION_CLASS ||
                    c.hasAnnotation(FqName("kotlin.Deprecated"))
            )
                return
            types.add(c)
            if (c.kind == ClassKind.OBJECT) objs.add(c)
            for (d in c.declarations) when (d) {
                is IrConstructor -> if (c.kind == ClassKind.CLASS) add(d)
                is IrSimpleFunction -> if (!d.isFakeOverride) add(d)
                is IrProperty ->
                    if (
                        !d.isFakeOverride &&
                            !d.isConst &&
                            !d.hasAnnotation(FqName("kotlin.Deprecated"))
                    ) {
                        d.getter?.let { add(it) }
                        d.setter?.let { add(it) }
                    }
                is IrClass -> cls(d)
                is IrEnumEntry -> entries.add(d)
                else -> {}
            }
        }
        val listed = HashSet<String>()
        for (l in f.readLines()) {
            val t = l.trim()
            if (t.isEmpty() || t.startsWith("#")) continue
            listed.add(t.drop(2).substringBeforeLast('/').replace('/', '.'))
            if (t.startsWith("b ")) {
                val n = t.removePrefix("b ")
                pluginContext
                    .referenceClass(
                        ClassId(
                            FqName(n.substringBeforeLast('/')),
                            FqName(n.substringAfterLast('/')),
                            false,
                        )
                    )
                    ?.owner
                    ?.let { bridges.add(it) }
                continue
            }
            val isC = t.startsWith("c ")
            val n = t.removePrefix("c ").removePrefix("f ")
            val pk = FqName(n.substringBeforeLast('/').replace('/', '.'))
            val nm = n.substringAfterLast('/')
            try {
                if (isC)
                    pluginContext.referenceClass(ClassId(pk, FqName(nm), false))?.owner?.let {
                        cls(it)
                    }
                else {
                    val ci = CallableId(pk, Name.identifier(nm))
                    for (s in pluginContext.referenceFunctions(ci)) add(s.owner)
                    for (s in pluginContext.referenceProperties(ci)) if (!s.owner.isConst) {
                        s.owner.getter?.let { add(it) }
                        s.owner.setter?.let { add(it) }
                    }
                }
            } catch (e: Exception) {
                System.err.println("[overdub] surface $t: $e")
            }
        }
        if (o["libraries"] != "off") {
            val used = LibraryUse(moduleFragment, listed, absentPackages(o))
            val names = LibraryNames(pluginContext)
            for (p in used.packages.sorted()) {
                val pk = FqName(p)
                for (n in names.classes(pk)) pluginContext
                    .referenceClass(ClassId(pk, n))
                    ?.owner
                    ?.takeIf { it.kotlinFqName.parent() == pk } // not the target of a type alias
                    ?.let { used.classes.add(it) }
                for (n in names.callables(pk)) {
                    val ci = CallableId(pk, n)
                    for (x in pluginContext.referenceFunctions(ci)) add(x.owner)
                    for (x in pluginContext.referenceProperties(ci)) if (!x.owner.isConst) {
                        x.owner.getter?.let { add(it) }
                        x.owner.setter?.let { add(it) }
                    }
                }
            }
            for (c in used.classes) if (c.declarations.size <= LibraryUse.LARGE) cls(c)
        }
        if (cs.isEmpty() || comp == null) return
        val b = pluginContext.irBuiltIns
        val sf =
            pluginContext.irFactory.buildFun {
                name = Name.identifier("overdub\$surface")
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
