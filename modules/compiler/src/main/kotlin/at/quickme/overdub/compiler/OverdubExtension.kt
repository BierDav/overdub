@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.OVERDUB_SAVED
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.constant
import at.quickme.overdub.compiler.codegen.ctorInit
import at.quickme.overdub.compiler.codegen.delegation
import at.quickme.overdub.compiler.codegen.isDefaultAccessor
import at.quickme.overdub.compiler.codegen.isExtendable
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.isVolatile
import at.quickme.overdub.compiler.codegen.kindOf
import at.quickme.overdub.compiler.codegen.loc
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.host.hostBuild
import at.quickme.overdub.compiler.host.unfinished
import at.quickme.overdub.compiler.parts.Others
import at.quickme.overdub.compiler.patch.Hash
import at.quickme.overdub.compiler.patch.Safety
import at.quickme.overdub.compiler.patch.patch
import at.quickme.overdub.op.Op
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import org.jetbrains.kotlin.backend.common.extensions.*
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
        get() = at.quickme.overdub.compiler.codegen.loc(owner)
}

/**
 * Generated accessor of a Compose resource.
 *
 * @param content changes with what the resource contains. All texts of a language share one file,
 *   so a text can move in it without a change. The installed app then finds it at the old place in
 *   its own file, and its own accessor is still right.
 * @param code changes with everything the accessor knows: path, offset, size, qualifiers, hash
 */
internal class Res(
    val p: IrProperty,
    val path: String,
    val content: String,
    val code: String,
    val items: List<IrConstructorCall>,
    val hash: Int?,
) {
    val isText = p.getter?.returnType?.classFqName in TEXTS
}

internal class Member(val sig: String, val overrides: List<String>)

/**
 * The files in an order that has nothing to do with the folder of the project. The numbers and with
 * them the ID of a store build come from it, and updates are often built on another computer.
 */
internal fun IrModuleFragment.sources(): List<IrFile> = files.sortedWith(FILE_ORDER)

internal val FILE_ORDER: Comparator<IrFile> =
    compareBy(
        { it.packageFqName.asString() },
        { it.fileEntry.name.substringAfterLast('/') },
        { it.fileEntry.name },
    )

internal const val TEMPLATES = "at.quickme.overdub.templates"

/** Whether it is one of our templates. Every module has them in a package of its own. */
internal fun IrFile.isTemplate() =
    packageFqName.asString().let { it == TEMPLATES || it.startsWith("$TEMPLATES.") }

class OverdubExtension(internal val options: Options, internal val log: MessageCollector) :
    IrGenerationExtension {
    internal val devSources
        get() = options.devSources

    internal val devOptions
        get() = options

    internal val clr: Boolean
        get() = options.main["clr"] == "1"

    internal val o: Map<String, String>
        get() = options.main

    /** Visible with `--info`. A normal build must not warn: some projects turn that into errors. */
    internal fun info(s: String) = log.report(CompilerMessageSeverity.INFO, "[overdub] $s")

    internal fun warn(s: String) = log.report(CompilerMessageSeverity.WARNING, "[overdub] $s")

    internal fun appClasses(m: IrModuleFragment): List<IrClass> {
        val r = ArrayList<IrClass>()
        fun go(d: IrDeclaration) {
            if (d is IrClass) {
                r.add(d)
                d.declarations.forEach { go(it) }
            }
            if (d is IrEnumEntry) d.correspondingClass?.let { go(it) }
        }
        for (f in m.sources()) f.declarations.forEach { go(it) }
        return r
    }

    /** The generated files. Every module has its own copy, in a package below this one. */
    internal fun skipFile(f: IrFile) = f.isTemplate()

    /** What is in the app besides the Kotlin code, one thing in each line. */
    internal fun contents(): List<String> = o["contents"]?.let { File(it).readLines() }.orEmpty()

    /** The other modules that updates can change. */
    internal val others by lazy { Others(o["part"].orEmpty(), options.modules) }

    /**
     * Whether the installed app has no way to this function: all code that uses it is in the
     * update.
     */
    internal fun isOnlyInUpdate(g: Gen, f: IrFunction): Boolean {
        if (f is IrConstructor) return g.isInterp(f.parentAsClass) || g.createsItself(f)
        val p = (f as IrSimpleFunction).correspondingPropertySymbol?.owner
        return p != null && f.isDefaultAccessor() && p in g.newProps
    }

    internal fun resources(m: IrModuleFragment, t: Safety): Map<String, Res> {
        val r = LinkedHashMap<String, Res>()
        for (f in m.sources()) for (p in f.declarations.filterIsInstance<IrProperty>()) {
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
    internal val keepRe = o["keep"]?.let(::Regex)

    internal fun kept(d: IrDeclaration): Boolean {
        var x: IrDeclaration = d
        while (true) {
            val n =
                when (x) {
                    is IrClass -> x.kotlinFqName.asString()
                    is IrProperty -> x.name.asString()
                    // the start value of a property
                    is IrField -> x.correspondingPropertySymbol?.owner?.name?.asString()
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

    internal val glued = HashSet<IrFunction>()

    /** Uses of swapped declarations in glue code: [f] gets the place, the used declaration. */
    internal fun glueUses(
        m: IrModuleFragment,
        host: IrClass,
        f: (IrDeclaration, IrDeclaration) -> Unit,
    ) {
        for (fi in m.sources()) if (!skipFile(fi)) {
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
    internal fun items(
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
            if (i.constant() != null) return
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
        for (f in m.sources()) if (!skipFile(f)) f.declarations.forEach { decl(it, null) }
        return r
    }

    internal fun constKey(f: IrFunction): String {
        if (f !is IrSimpleFunction || !f.isDefaultAccessor()) return ""
        val p = f.correspondingPropertySymbol?.owner ?: return ":D"
        return ":D" + (kept[p] ?: propSig(p))
    }

    /**
     * Fields that an extended class keeps, with their signature in the installed app. Only a
     * constructor cares about another start value, not everyone who reads the field.
     */
    internal val kept = HashMap<IrProperty, String>()

    /** The manifest has one entry per line and tabs between its columns. */
    internal fun String.oneLine() = if (any { it < ' ' }) sha(this) else this

    /**
     * The installed app keeps the value of a top-level property in the class of its file. If the
     * property has moved to another file, the patch has to bring its own.
     */
    internal fun staticSig(p: IrProperty) =
        propSig(p) + ((p.parent as? IrFile)?.let { "@" + Keys.file(it) } ?: "")

    /** A field keeps its value in the installed class as long as this stays the same. */
    internal fun fieldKey(f: IrField) =
        Keys.cls(f.parentAsClass) + "." + f.name + ":" + Keys.ty(f.type)

    internal fun fieldSig(f: IrField) =
        f.correspondingPropertySymbol?.owner?.let(::propSig) ?: Keys.ty(f.type)

    internal fun delegationSig(c: IrConstructor) = sha(txt!!.text(c.delegation()))

    internal fun propSig(p: IrProperty): String {
        val i = p.backingField?.initializer?.expression
        // in front of the value, like the type: the installed field cannot become another one
        return (p.backingField?.let { Keys.ty(it.type) + if (it.isVolatile()) "@V" else "" }
            ?: "-") +
            // Without a start value, an `init` block may set it: that is another constructor.
            (i?.let { "=" + (it.constant()?.oneLine() ?: "?") } ?: "") +
            (if (p.isLateinit) "L" else "")
    }

    internal var txt: Safety? = null

    /**
     * Native field access goes through named thunks. Only literal initializers can move
     * independently of each other and the rest of the constructor.
     */
    internal fun independentFields(c: IrClass): Boolean =
        c.kind == ClassKind.CLASS &&
            !c.isData &&
            !c.isValue &&
            c.declarations.all { d ->
                when (d) {
                    is IrAnonymousInitializer,
                    is IrField -> false
                    is IrProperty ->
                        d.backingField == null ||
                            d.backingField?.initializer?.expression?.constant() != null
                    else -> true
                }
            }

    /** Everything about a class that native code relies on without calling it. */
    internal fun shape(c: IrClass, byName: Boolean = false): String {
        val sb = StringBuilder(base(c))
        val declarations =
            if (byName) c.declarations.sortedBy { (it as? IrProperty)?.name?.asString() }
            else c.declarations
        for (d in declarations) when (d) {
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
    internal fun members(c: IrClass): Map<IrSimpleFunction, String> =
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

    /** The part of the shape that a patch cannot change without replacing the class. */
    internal fun base(c: IrClass): String {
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

    internal fun statProps(cs: List<IrClass>, m: IrModuleFragment) =
        m.files
            .filter { !skipFile(it) }
            .flatMap { it.declarations.filterIsInstance<IrProperty>() } +
            cs.filter { it.kind == ClassKind.OBJECT }
                .flatMap { it.declarations.filterIsInstance<IrProperty>() }

    /** Library functions by name; property getters as "<get-name>". */
    internal fun refs(ctx: IrPluginContext): (String, String) -> List<IrSimpleFunction> = { p, n ->
        if (n.startsWith("<get-"))
            ctx.referenceProperties(
                    CallableId(FqName(p), Name.identifier(n.substring(5, n.length - 1)))
                )
                .mapNotNull { it.owner.getter }
        else ctx.referenceFunctions(CallableId(FqName(p), Name.identifier(n))).map { it.owner }
    }

    internal fun isAndroid(ctx: IrPluginContext) =
        ctx.referenceClass(ClassId.fromString("android/os/Bundle")) != null

    /** Null also if the runtime is that of beta.10 or before, which cannot save an entry. */
    internal fun serializable(ctx: IrPluginContext): IrClass? =
        ctx.referenceClass(ClassId.fromString("java/io/Serializable"))?.owner?.takeIf {
            ctx.referenceFunctions(
                    CallableId(FqName("at.quickme.overdub"), Name.identifier(OVERDUB_SAVED))
                )
                .isNotEmpty()
        }

    internal fun findGlued(m: IrModuleFragment, host: IrClass) {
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

    internal fun hashes(h: Hash, its: List<Item>, t: Safety) {
        for (i in its) {
            val x = i.g
            i.why = i.bad ?: if (x == null) "not translated" else t.bad(x)
            i.hash = if (i.why == null) h.of(x!!) else "X" + sha(t.text(i.fn ?: i.e))
        }
    }

    internal fun build(g: Gen, i: Item) {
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

    /** For the manifest, see [Toolchain]. */
    internal val toolchain by lazy {
        "kotlin ${KotlinCompilerVersion.VERSION}\tplugin $plugin" +
            (if (clr) " clr" else "") +
            "\tformat ${Op.FORMAT}\toverdub ${o["version"] ?: "?"}"
    }

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) =
        try {
            build(moduleFragment, pluginContext)
        } finally {
            Keys.forget()
        }

    private fun build(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        val m = moduleFragment
        val mode = o["mode"] ?: return
        val jvm = pluginContext.platform?.isJvm() == true
        val initial = o["initial"]?.let(::File)
        if (initial != null) {
            val expected = File(initial, "sources").readLines().map { it.drop(65) }
            val compiled = m.files.mapTo(hashSetOf()) { it.fileEntry.name }
            if (expected.isEmpty() || !compiled.containsAll(expected)) return
            options.main["comparison"] = initial.path
            options.main["out"] = File(initial, "pending").path
            options.main["report"] = File(initial, "report").path
        }
        val early = unfinished(m)
        if (early != null) {
            log.report(CompilerMessageSeverity.ERROR, "[overdub] $early")
            return
        }
        try {
            toolchain
        } catch (e: IOException) {
            val problem = "Overdub cannot read its own code, which every update is compared with"
            log.report(CompilerMessageSeverity.ERROR, "[overdub] $problem: $e. Build again")
            return
        }
        others.locate(pluginContext)
        Keys.others = others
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
        if (mode == "patch" || mode == "dev") {
            patch(m, classes, host, templates, rt, jvm, pluginContext)
            // The update is written, and nobody uses the classes of this build. For hot reload this
            // saves the compiler the second half of its work on the JVM, and the next save does not
            // have to wait. Some mistakes are only found there, so a real update needs it. The
            // modules that are compiled against this one need it, too.
            if (
                jvm &&
                    mode == "dev" &&
                    initial == null &&
                    (others.name == "" || o["comparison"] != null)
            )
                for (f in m.files) f.declarations.clear()
        } else hostBuild(m, classes, host, templates, rt, jvm, pluginContext, mode, options)
    }
}

/** Only once, because the code of a running compiler stays the same. */
private val plugin by lazy {
    hashOf(File(OverdubExtension::class.java.protectionDomain.codeSource.location.toURI()))
}

/**
 * A store build keeps this hash, and every update has to have the same one. So an error is better
 * than the hash of what could be read.
 *
 * @param code the JAR, or in the tests of this repository the directory with the classes
 */
internal fun hashOf(code: File): String {
    val hash = MessageDigest.getInstance("SHA-256")
    val files = code.walk().onFail { _, e -> throw e }.filter { it.isFile }.sorted().toList()
    if (files.all { it.length() == 0L })
        throw NoSuchFileException(code, reason = "nothing is there")
    for (file in files) hash.update(file.readBytes())
    return hash.digest().take(8).joinToString("") { "%02x".format(it) }
}
