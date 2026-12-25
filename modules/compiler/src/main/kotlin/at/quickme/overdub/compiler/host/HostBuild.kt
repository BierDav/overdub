@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.ComposeFiles
import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.Options
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Native
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.created
import at.quickme.overdub.compiler.codegen.creation
import at.quickme.overdub.compiler.codegen.delegation
import at.quickme.overdub.compiler.codegen.hasDefaultsInProperties
import at.quickme.overdub.compiler.codegen.hasInit
import at.quickme.overdub.compiler.codegen.instanceFields
import at.quickme.overdub.compiler.codegen.isAny
import at.quickme.overdub.compiler.codegen.isExtendable
import at.quickme.overdub.compiler.codegen.isForSubclasses
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.isSusp
import at.quickme.overdub.compiler.codegen.isZero
import at.quickme.overdub.compiler.codegen.loc
import at.quickme.overdub.compiler.codegen.mk
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.protectedLibraryMembers
import at.quickme.overdub.compiler.codegen.protectedOfBridge
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.codegen.root
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.codegen.usesComposables
import at.quickme.overdub.compiler.parts.Entry
import at.quickme.overdub.compiler.parts.Exporter
import at.quickme.overdub.compiler.parts.Exports
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.forJava
import at.quickme.overdub.compiler.patch.FullSwap
import at.quickme.overdub.compiler.patch.Hash
import at.quickme.overdub.compiler.patch.Link
import at.quickme.overdub.compiler.patch.Safety
import at.quickme.overdub.compiler.patch.Texts
import at.quickme.overdub.compiler.patch.force
import at.quickme.overdub.compiler.patch.slots
import at.quickme.overdub.compiler.sources
import at.quickme.overdub.op.Op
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

/**
 * The store build: gives every function an entry check, generates direct calls to everything an
 * update may use and writes the manifest. With [mode] `force` it also writes an update that
 * contains every function.
 */
internal fun OverdubExtension.hostBuild(
    m: IrModuleFragment,
    classes: List<IrClass>,
    host: IrClass,
    templates: List<IrSimpleFunction>,
    rt: (String) -> IrSimpleFunction,
    jvm: Boolean,
    pluginContext: IrPluginContext,
    mode: String,
    options: Options,
) {
    val surface = options.found
    val scratch =
        host.file.declarations.filterIsInstance<IrSimpleFunction>().firstOrNull {
            it.name.asString() == LibrarySurface.SCRATCH
        }
    if (scratch != null) host.file.declarations.remove(scratch)
    val calls = ArrayList<IrFunction>(surface.plain)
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
                if (f.name.asString() in surface.names) calls.add(f)
                if (f.name.asString() == "<unsafe-coerce>")
                    (expression.arguments[0] as? IrConst)?.let { c ->
                        if (c.value != null && expression.type.classOrNull?.owner?.isValue == true)
                            zeros.add(expression to c.value)
                    }
                super.visitCall(expression)
            }

            override fun visitConstructorCall(expression: IrConstructorCall) {
                if (expression.symbol.owner.parentAsClass.isValue)
                    calls.add(expression.symbol.owner)
                super.visitConstructorCall(expression)
            } // Kotlin/Native form of the same placeholder

            override fun visitContainerExpression(expression: IrContainerExpression) {
                if (expression.isZero()) zeros.add(expression to null)
                super.visitContainerExpression(expression)
            }
        }
    )
    val takesTexts = Texts.connect(m, pluginContext)
    val contents = contents()
    val resourceCalls = ResourceCalls(m, pluginContext)
    val takesFiles = resourceCalls.connect()
    val composeFiles = ComposeFiles(o["resources"], m)
    val absent = AbsentLibraries(m, options.absentPackages)
    val g =
        Gen(
                jvm,
                m,
                emptySet(),
                emptySet(),
                HashMap<String, IrSimpleFunction>(),
                rt,
                pluginContext.irBuiltIns,
                others,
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
    var full: FullSwap? = null
    if (o["repl"] != "off") {
        val x = FullSwap(this, m, classes, host, g.templates, rt, jvm, pluginContext, null)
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
                Gen(jvm, m, setOf(c), emptySet(), g.templates, rt, pluginContext.irBuiltIns, others)
                    .also { it.refs = refs(pluginContext) }
            y.translate(c)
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
    fun isOfApp(d: IrDeclaration) = g.isApp(d) || g.isOther(d)
    for (c in classes) {
        if (c === host || c.isInsideCode() || c.kind == ClassKind.ANNOTATION_CLASS || c.isExpect)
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
                        x.real().let {
                            (g.isApp(it) && it.body != null || g.isOther(it) && g.hasBody(it)) &&
                                !it.isFakeOverride
                        }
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
            for (k in c.constructors) k.creation(::isOfApp)?.let(::reg)
            val sup =
                c.superTypes
                    .mapNotNull { it.classOrNull?.owner }
                    .firstOrNull { it.kind == ClassKind.CLASS && !it.isAny() }
            // with another constructor of the base class than today
            for (k in sup?.constructors.orEmpty()) if (
                k.visibility == DescriptorVisibilities.PUBLIC &&
                    k.parameters.size < 60 &&
                    k.isForSubclasses()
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
    for (f in m.sources()) if (!skipFile(f)) f.declarations.forEach { walk(it) }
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
    for (f in m.sources()) if (!skipFile(f) && f.hasInit())
        reg(Native(Keys.touch(f), f, "touch", null))
    for (i in its) if (i.bad != null || i.g?.bad != null) harvest(g, i)
    for (i in its) if (i.reinit()) {
        val f = i.owner as IrField
        reg(Native("sf:" + Keys.fld(f), f.outerFile(), "sf", f))
        reg(Native("gf:" + Keys.fld(f), f.outerFile(), "gf", f))
    }
    // JVM/Android only: the bytecode inliner cannot take library inline functions in this form if
    // they suspend or have to do with composables, so only the ones the app uses get a thunk
    for (f in calls) if (jvm && f.isInline && (f.isSuspend || f.usesComposables())) continue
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
    for (c in surface.bridges) reg(
        Native(
            "bridge:|" + Keys.cls(c),
            null,
            "bridge",
            null,
            extra = Pair(null as IrClass?, listOf(c)),
        )
    )
    for ((e, v) in zeros) reg(
        Native(
            "zero:" + Keys.ty(e.type) + (if (v != null) "=$v" else ""),
            null,
            "zero",
            e.type,
            extra = e,
        )
    )
    for (c in surface.objs) reg(Native("obj:" + Keys.cls(c), null, "obj", c))
    for (e in surface.entries) reg(
        Native("entry:" + Keys.cls(e.parentAsClass) + "." + e.name, null, "entry", e)
    )
    for (c in surface.types) {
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
            for (d in root.protectedLibraryMembers(::isOfApp)) {
                val key = n.key.substringBefore('#')
                reg(protectedOfBridge(key, n.file, d, false))
                if (d is IrField && !d.isFinal) reg(protectedOfBridge(key, n.file, d, true))
            }
        }
    val h = Hash(g, ::constKey)
    hashes(h, its, txt!!)
    val resOf = resources(m, txt!!)
    val order = LinkedHashMap<String, String>()
    for (f in m.sources()) if (!skipFile(f))
        order[Keys.touch(f)] = txt!!.line(txt!!.seq(f.declarations))
    for (c in classes) if (
        c.kind == ClassKind.OBJECT && !c.isInsideCode() && c !== host && !skipFile(c.file)
    )
        order[Keys.cls(c)] = txt!!.line(txt!!.seq(c.declarations))
    System.getenv("OVERDUB_SYM")?.let {
        File(it + "-a").writeText(h.text.entries.joinToString("\n") { e -> e.key + "\t" + e.value })
    }
    val exports = Exports(others.name, host.kotlinFqName.asString())
    val everything = { _: IrFunction -> true }
    val exporter = Exporter(this, g, h, txt!!, exports, everything.takeIf { mode == "force" })
    if (others.name != "") exporter.addAll(m, host)
    val forJava = forJava(g, h, txt!!, m, host)
    g.natives.values.removeIf(absent::affects)
    val neighbors = Neighbors(others, g, pluginContext)
    if (neighbors.uses.size > MOST_MODULES)
        return log.report(
            CompilerMessageSeverity.ERROR,
            "[overdub] the app has ${neighbors.uses.size} other modules with the plugin, and an update can change no more than $MOST_MODULES. Leave out the plugin at.quickme.overdub in some of them",
        )
    neighbors.leaveOut(g.natives.values)
    val isPart = others.name != ""
    val th =
        Thunks(
            pluginContext,
            g,
            host.file,
            jvm,
            host.takeIf { isPart },
            if (isPart) "_" + sha(others.name).take(8) else "",
        )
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
            // An update knows the content of the app, not only its functions, so two builds with
            // different code must not take each other's updates.
            val content =
                listOf(th.ids, th.bmIds, shapes, props, order, resOf.mapValues { it.value.content })
                    .joinToString("\n") { it.entries.joinToString() } +
                    (layout + overridable + its.map { "${it.id} ${it.hash} ${it.key}" })
                        .joinToString("\n") +
                    composeFiles.hashes +
                    toolchain +
                    (neighbors.uses + neighbors.cutOff).joinToString("") {
                        it.exports.name + it.installed.hostId
                    } +
                    contents.joinToString("") { it + "\n" }
            hostId = sha(content)
            hostId
        },
        n,
        neighbors.hosts,
    )
    val slots = its.mapNotNull { i ->
        i.fn?.let { slots(it) { e -> txt!!.text(e) } }?.let { i.key to it }
    }
    for (i in its) if (i.id >= 0) instrument(pluginContext, th, g, i, host.takeIf { isPart })
    if (takesFiles) resourceCalls.redirect()
    val bad = its.filter { it.why != null }
    info(
        "release: ${its.size} functions, $n with entry check, ${bad.size} not translatable, ${th.ids.size}/$nativeN thunks, ${th.failed.size} failed, ${th.bridges.size} bridges, host $hostId"
    )
    val lines = buildList {
        add("H\t$hostId")
        add("V\t" + toolchain)
        // First its name, so that `overdub` sees at once that this is not an app.
        if (isPart) addAll(exports.lines())
        for (p in neighbors.uses) add("m\t${p.exports.name}\t${p.installed.hostId}")
        for (p in neighbors.cutOff) add("Z\t${p.exports.name}\t${p.installed.hostId}")
        for ((k, v) in th.ids) add(
            "${if (neighbors.isHidden(g.natives.getValue(k))) "n" else "N"}\t$v\t$k"
        )
        for ((k, v) in th.bmIds) add("B\t$v\t$k")
        for (i in its) add("F\t${i.id}\t${i.hash}\t${i.key}")
        for ((k, v) in shapes) add("C\t$v\t$k")
        addAll(layout + overridable)
        for ((k, v) in props) add("P\t$v\t$k")
        for ((k, v) in order) add("O\t$k\t$v")
        for ((k, v) in resOf) add("R\t${v.content}\t$k\t${v.code}")
        for (i in its) if (i.g?.sync == true) add("M\t${i.key}")
        for ((k, v) in slots) add(
            listOf(
                    "S",
                    v.shape,
                    v.keys.joinToString(",") { it.value.toString() },
                    v.calls.joinToString(",") { "${it.name}=${it.arguments}" },
                    k,
                )
                .joinToString("\t")
        )
        for ((k, v) in composeFiles.hashes) add("U\t$v\t$k")
        if (takesTexts) add("T\ttexts")
        if (takesFiles) add("T\tfiles")
        if (resourceCalls.needsFontFiles) add("T\tfontFiles")
        if (isPart) for (c in contents) add("I\t$c")
        for (line in forJava?.lines().orEmpty()) add("j\t$line")
        for (i in bad) add("X\t${i.key}\t${i.loc} ${i.bad ?: i.g?.bad ?: i.why}")
        for ((k, v) in th.failed) add("Y\t$k\t$v")
    }
    o["manifest"]?.let { File(it).writeText(lines.joinToString("\n", postfix = "\n")) }
    if (mode == "force") { // patch that contains every function, for differential tests
        val x = full
        val part = Part(Manifest(lines), exports)
        if (o["cls"] != "all" || x == null) force(g, its, th, part, exporter.names)
        else {
            Keys.isInterp = x.g::isInterp
            part.isPatched = { _, f -> f != null && !kept(f) }
            part.replaces = true
            val en = x.entries(its.associate { it.key to it.id })
            en.mapTo(part.entries) { (id, f) -> Entry(id, f, "") }
            val l = Link(x.g, part)
            val bytes = l.write(o["label"] ?: "full")
            if (l.errors.isNotEmpty()) warn("full link: " + l.errors.take(8))
            File(o["out"]!!).writeBytes(bytes)
            File(o["out"]!! + ".info")
                .writeText(
                    "entries=${en.size} of=$n\n" + l.errors.joinToString("\n") + "\n" + l.dump()
                )
        }
    }
}

/** The numbers of the modules have to fit in front of [Op.PART], and 0 starts the app. */
private const val MOST_MODULES = Int.MAX_VALUE ushr Op.PART

/**
 * A function that cannot be translated today may be fixed by a patch tomorrow: keep the library
 * calls it uses reachable.
 */
private fun OverdubExtension.harvest(g: Gen, i: Item) {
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
                        g.isOther(f) ||
                        f.typeParameters.any { it.isReified } ||
                        f.hasAnnotation(FqName("kotlinx.cinterop.private.CCall")) &&
                            f.parameters.any { it.varargElementType != null }
                )
                    return
                val p = (f.parent as? IrPackageFragment)?.packageFqName?.asString()
                if (
                    p == "kotlin.private.ir" ||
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
                                ((expression.arguments.getOrNull(it) as? IrConst)?.value as? Int)
                                    ?: return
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
 * Which combinations of omitted default arguments get a thunk for library functions the app did not
 * call.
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
            opt.indices.filter { x and (1 shl it) != 0 }.fold(0L) { a, i -> a or (1L shl opt[i]) }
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

/** `overdubOn && overdubCheck(id)`: without a patch this is one load and one branch. */
private fun IrBuilderWithScope.guard(
    ctx: IrPluginContext,
    on: IrSimpleFunction,
    c: IrExpression,
): IrExpression = irIfThenElse(ctx.irBuiltIns.booleanType, irCall(on), c, irFalse())

/** @param part the host object if this is not the module that starts the app */
private fun OverdubExtension.instrument(
    ctx: IrPluginContext,
    th: Thunks,
    g: Gen,
    i: Item,
    part: IrClass?,
) {
    val on =
        ctx.referenceProperties(
                CallableId(FqName("at.quickme.overdub"), Name.identifier("overdubOn"))
            )
            .single()
            .owner
            .getter!!
    val suffix = if (part == null) "" else "In"
    val chk = th.rt("overdubCheck$suffix")
    val call = th.rt("overdubCall$suffix")
    val callS = th.rt("overdubCall${suffix}S")
    /** A call of one of these with the number of the function in front of [arguments]. */
    fun IrBuilderWithScope.ask(f: IrSimpleFunctionSymbol, vararg arguments: IrExpression) =
        irCall(f).also { c ->
            val all = listOfNotNull(part?.let { irGetObject(it.symbol) }, irInt(i.id)) + arguments
            all.forEachIndexed { n, a -> c.arguments[n] = a }
        }
    val f = i.fn
    if (f != null) {
        // Kotlin/JVM takes for granted that a delegated member only passes the call on, and leaves
        // out the code for a suspension. With the check it does more than that.
        if (f.isSusp && f.origin == IrDeclarationOrigin.DELEGATED_MEMBER)
            f.origin = IrDeclarationOrigin.DEFINED
        val bl = DeclarationIrBuilder(ctx, f.symbol, f.startOffset, f.startOffset)
        val b = f.body!!
        val stm =
            with(bl) {
                val c =
                    ask(
                        if (f.isSusp) callS else call,
                        irVararg(ctx.irBuiltIns.anyNType, f.parameters.map { irGet(it) }),
                    )
                irIfThen(
                    ctx.irBuiltIns.unitType,
                    guard(ctx, on, ask(chk)),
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
            val self = i.owner.parentClassOrNull?.takeIf { g.loadsItself(it) }?.thisReceiver
            val arguments = i.params.map { if (it === self) irNull() else irGet(it) }
            ask(call, irVararg(ctx.irBuiltIns.anyNType, arguments)) to guard(ctx, on, ask(chk))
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
