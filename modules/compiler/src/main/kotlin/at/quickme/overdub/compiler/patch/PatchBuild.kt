@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.Annotations
import at.quickme.overdub.compiler.ComposeFiles
import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.ModuleState
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.Toolchain
import at.quickme.overdub.compiler.changesSeen
import at.quickme.overdub.compiler.codegen.Extended
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.SAVED_ENTRIES
import at.quickme.overdub.compiler.codegen.SavedState
import at.quickme.overdub.compiler.codegen.UNORDERED
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.constant
import at.quickme.overdub.compiler.codegen.create
import at.quickme.overdub.compiler.codegen.creation
import at.quickme.overdub.compiler.codegen.delegation
import at.quickme.overdub.compiler.codegen.instanceFields
import at.quickme.overdub.compiler.codegen.isAny
import at.quickme.overdub.compiler.codegen.isDefaultAccessor
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.isOrdered
import at.quickme.overdub.compiler.codegen.isSerializable
import at.quickme.overdub.compiler.codegen.loc
import at.quickme.overdub.compiler.codegen.missingEnums
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.codegen.savedNames
import at.quickme.overdub.compiler.parts.Clashes
import at.quickme.overdub.compiler.parts.Content
import at.quickme.overdub.compiler.parts.Entry
import at.quickme.overdub.compiler.parts.Exporter
import at.quickme.overdub.compiler.parts.Exports
import at.quickme.overdub.compiler.parts.Look
import at.quickme.overdub.compiler.parts.Manifest
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.PartFile
import at.quickme.overdub.compiler.parts.changedOutside
import at.quickme.overdub.compiler.parts.forJava
import at.quickme.overdub.compiler.parts.isForOthers
import at.quickme.overdub.compiler.parts.isJava
import at.quickme.overdub.compiler.parts.superNames
import at.quickme.overdub.compiler.problems
import at.quickme.overdub.compiler.sources
import java.io.File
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

internal fun OverdubExtension.patch(
    m: IrModuleFragment,
    classes: List<IrClass>,
    host: IrClass,
    templates: List<IrSimpleFunction>,
    rt: (String) -> IrSimpleFunction,
    jvm: Boolean,
    pluginContext: IrPluginContext,
) {
    o["refused"]?.let { File(it).delete() }
    val manifest = File(o["manifest"]!!)
    if (!manifest.exists()) {
        // the module that starts the app says what is wrong
        return refuse(Manifest(emptyList()), emptyList())
    }
    val released = Manifest(manifest.readLines())
    val isOther =
        released.toolchain.isNotEmpty() && !Toolchain(released).isSame(Toolchain(toolchain))
    val installed = if (isOther) asIfBuiltHere(released) ?: return else released
    if (others.parts.any { it.isBroken }) {
        // without them, everything that uses them would look wrong, too
        val errs = others.parts.flatMapTo(LinkedHashSet()) { it.errors }
        // the module that starts the app does not know this one
        for (p in others.parts) if (p.isCompileOnly && p.isBroken && p.errors.isEmpty())
            errs.add(
                "the release has no files of the module '${p.exports.name}', which this one only uses to compile (compileOnly). Let the app depend on it, and make a new store build"
            )
        if (others.name == "") neighborsOf(Part(installed, Exports("", "")), others.parts, errs)
        return refuse(installed, errs)
    }
    val ids = installed.natives
    val fns = installed.functions
    val shapes = installed.shapes
    val props = installed.properties
    val order = installed.order
    val sync = installed.synchronized
    val fields = installed.fields
    val olds = installed.overridable
    val offered = others.parts.flatMapTo(HashSet(ids.keys)) { it.offered }
    fun refuse(reasons: Collection<String>) = refuse(installed, reasons)
    val tm = HashMap<String, IrSimpleFunction>()
    val isAndroid = isAndroid(pluginContext)
    val savesEntries = SAVED_ENTRIES in installed.resources.takes
    fun gen(a: Set<IrClass>, b: Set<IrProperty>) =
        Gen(jvm, m, a, b, tm, rt, pluginContext.irBuiltIns, others, clr).also {
            it.refs = refs(pluginContext)
            it.serializable = serializable(pluginContext)
            it.typeTokens = options.typeTokens
            if (isAndroid) it.savedState = SavedState(it, savesEntries, o["mode"] == "dev")
        }
    gen(emptySet(), emptySet()).let { x -> for (t in templates) tm[x.tkey(t)] = t }
    val full = o["full"] == "1"
    if (full && (others.name != "" || others.parts.isNotEmpty()))
        return refuse(
            listOf("a full patch can only be made for an app with the plugin in one single module")
        )
    findGlued(m, host)
    // The code of a resource points into files of the installed app, so a patch has to carry those
    // that are new or changed.
    val resources = resources(m, Safety(gen(emptySet(), emptySet()), ::constKey))
    val prepared = ComposeFiles(o["resources"], m)
    val brought = Resources(resources, installed.resources, prepared, pluginContext, full)
    val takesFiles = "files" in installed.resources.takes
    val accessorsOfRes = resources.values.mapTo(HashSet()) { it.p }
    val filesForAll = brought.forAll(ResourceUses(m, prepared, accessorsOfRes, others, takesFiles))
    val problems = changedFiles(installed) + brought.problems
    if (problems.isNotEmpty()) return refuse(problems)
    val carried = brought.carried
    val notes = LinkedHashSet<String>()
    if (others.name == "") {
        val own = Part(installed, Exports("", ""))
        own.resources = filesForAll
        own.files = brought.patchFiles
        own.texts = brought.patchTexts
        val all = FileProblems(listOf(own) + others.parts.filter { !it.isCompileOnly })
        val stuck = all.find()
        if (stuck.isNotEmpty()) return refuse(others.parts.flatMap { it.errors } + stuck)
        notes += all.notes()
    }
    if (full) {
        val x =
            FullSwap(
                this,
                m,
                classes,
                host,
                tm,
                rt,
                jvm,
                pluginContext,
                { it in ids },
                savesEntries,
            )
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
        errs += startsTwice(installed.order, m, classes, t0)
        hashes(Hash(g0, ::constKey), i0, t0)
        for (i in i0) if (fns[i.key]?.second != i.hash && i.fn?.isInline != true)
            errs.add(
                "${i.loc}: ${i.key} is host glue and was changed or added; a full patch does not contain the glue"
            )
        Keys.isInterp = x.g::isInterp
        val part = Part(installed, Exports("", ""))
        part.isPatched = { _, f -> f != null && !kept(f) }
        part.replaces = true
        if (savesEntries) part.saves = savedNames(x.own)
        part.texts = brought.patchTexts
        part.files = brought.patchFiles
        val lc = java.util.IdentityHashMap<GFn, String>()
        for (i in x.its) i.g?.let { lc[it] = i.loc + ": " }
        en.mapTo(part.entries) { (id, f) -> Entry(id, f, lc[f] ?: "") }
        val l = Link(x.g, part)
        l.debugNames = o["names"] != "false"
        l.hasLines = l.debugNames
        val bytes = l.write(o["label"] ?: "patch")
        errs.addAll(l.errors)
        val rep =
            "full swap: ${en.size} entries, ${x.own.size} classes, ${x.np.size} static properties, functions in patch ${l.fns.size}, bytes ${bytes.size}\n" +
                notes.joinToString("") { "  note: $it\n" } +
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
    fun isOfApp(d: IrDeclaration) = d.outerFile()?.module === m || others.has(d)
    val errs = LinkedHashSet<String>()
    val s0 = Safety(gen(emptySet(), emptySet()), ::constKey)
    txt = s0
    val plain = own.associateWith { Keys.cls(it) }
    Keys.isInterp = {
        it in interp || (it.isInsideCode() && it.outerFile()?.module === m) || others.replaced(it)
    }
    // a new value is computed when it is first read; where that is not the same as a start of
    // the new version, an object is replaced as a whole and a file is refused
    val anonNp = LinkedHashSet<IrProperty>()
    lateinit var g: Gen
    lateinit var its: List<Item>
    lateinit var np: Set<IrProperty>
    lateinit var t: Safety
    var reload: HotReload? = null
    val changed = ArrayList<Item>()
    val fresh = ArrayList<Item>()
    // these have the content that the installed app knows
    val ownAccessors = carried.map { it.p }.toSet()
    val accessors = resources.values.mapTo(HashSet()) { it.p } - ownAccessors
    val enteredAccessors =
        ownAccessors.filterTo(HashSet()) { p ->
            p.getter?.let { fns[Keys.fn(it)] }.let { it != null && it.first >= 0 }
        }
    // Hot reload: the running app has kept the old ones, so the update needs fields of its own. The
    // functions that use them come into the update, too, and can tell others about the new ones.
    val movedLambdas = HashSet<IrProperty>()
    /**
     * Whether [some] can get a new value without a refusal: other modules do not see them, and
     * nothing in the order of start values stands against it.
     */
    fun fits(some: Set<IrProperty>) =
        some.none {
            others.name.isNotEmpty() &&
                it.parentClassOrNull?.holdsMovedLambdas() != true &&
                it.isForOthers()
        } &&
            some
                .mapTo(HashSet()) { it.parent }
                .all { owner ->
                    val (old, now) =
                        when (owner) {
                            is IrFile -> order[Keys.touch(owner)] to owner.declarations
                            is IrClass ->
                                if (owner in interp || owner.holdsMovedLambdas()) return@all true
                                else order[Keys.cls(owner)] to owner.declarations
                            else -> return@all false
                        }
                    val seq = s0.seq(now)
                    fun problems(late: Set<IrProperty>) =
                        s0.initDiff(old.orEmpty(), seq) { it.prop in late }.size
                    problems(np) == problems(np + some)
                }
    val refresh = Refresh(o["refreshed"]?.let(::File), installed, pluginContext) { s0.text(it) }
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
                (i.owner.parent is IrFile || i.owner.parentClassOrNull?.kind == ClassKind.OBJECT)
        }
    // classes with a constructor that cannot be translated
    val stubborn = HashSet<IrClass>()
    fun extend(c: IrClass): Extended? {
        if (c in stubborn || installed.bases[plain[c]!!] != base(c)) return null
        val fs = c.instanceFields()
        // the native getter of a lateinit property checks the field, others do not
        fun type(sig: String) = sig.substringBefore('=')
        if (fs.any { f -> fields[fieldKey(f)]?.let { type(it) != type(fieldSig(f)) } == true })
            return null
        val (entered, others) =
            c.constructors
                .filter { it.delegation() != null }
                .partition { installed.delegations[Keys.fn(it)] == delegationSig(it) }
        if (
            others.isNotEmpty() &&
                (c.modality != Modality.FINAL ||
                    c.isInner ||
                    others.any { k -> k.creation(::isOfApp)?.let { it.key !in ids } == true })
        )
            return null
        return Extended(c, fs.filter { fieldKey(it) !in fields }, entered.toSet())
    }
    val oldKeys =
        (others.parts.map { it.installed } + installed)
            .flatMap { it.overridable.values }
            .flatMapTo(HashSet()) { it.keys }
    val newMembers = LinkedHashSet<IrSimpleFunction>()
    /** Whether the patch can call the changed overridable members itself. */
    fun fits(c: IrClass, newKeys: Set<String>): Boolean {
        val old = olds[plain[c]!!].orEmpty()
        val now = members(c).entries.associate { Keys.fn(it.key) to it }
        if (old.keys == now.keys && old.all { now[it.key]!!.value == it.value.sig }) return true
        // native code creates the objects of a functional interface from lambdas
        if (c.kind !in listOf(ClassKind.CLASS, ClassKind.INTERFACE, ClassKind.OBJECT) || c.isFun)
            return false
        for ((k, e) in now) {
            val o = old[k]
            val f = e.key
            if (o != null) {
                if (o.sig != e.value) return false
            } else if (
                k in fns ||
                    "call:$k" in ids ||
                    f.allOverridden().any {
                        !it.isFakeOverride && it !in newMembers && !others.isNewMember(it)
                    }
            )
                return false
        }
        return old.all { (k, o) ->
            k in now || o.overrides.all { it in oldKeys && it !in newKeys && !others.isKnown(it) }
        }
    }
    for (c in own) if (plain[c]!! !in shapes) interp.add(c)
    while (true) {
        var ch = true
        // Native code cannot call these. So an enum with `A(Item(1))` counts as changed if
        // `Item(1)`
        // is one of them, and so does `constructor() : this(1)`, although their own code is the
        // same.
        val onlyHere = HashSet<IrConstructor>()
        while (ch) {
            ch = false
            s0.g.extended =
                onlyHere
                    .groupBy { it.parentAsClass }
                    .mapValues { (c, l) -> Extended(c, emptyList(), c.constructors.toSet() - l) }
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
            for (x in extended.values) if (onlyHere.addAll(x.onlyInUpdate())) ch = true
        }
        s0.g.extended = emptyMap()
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
                        !(it.name.asString().endsWith("\$stableprop") && Keys.prop(it) in props) &&
                        // A running app would keep the value that an accessor has already loaded.
                        (it in anonNp ||
                            it in ownAccessors ||
                            it in movedLambdas ||
                            props[Keys.prop(it)] != staticSig(it))
                }
                .toSet()
        var again = false
        // An init block sets it, and in a running app that has already run. Without a block it is a
        // field of Compose that its getter fills, or a `lateinit` that somebody sets later.
        for (p in np) if (p.backingField?.initializer == null) {
            val c = p.parentClassOrNull ?: continue
            val blocks = c.declarations.filterIsInstance<IrAnonymousInitializer>()
            if (blocks.none { !p.isLateinit || s0.uses(it, p) }) continue
            again = interp.add(c) || again
            notes.add("object ${c.name} is replaced: ${p.name} has no start value of its own")
        }
        for (c in own) if (c.kind == ClassKind.OBJECT && c !in interp)
            order[plain[c]!!]?.let { old ->
                for ((_, w) in s0.initDiff(old, s0.seq(c.declarations)) { it.prop in np }) {
                    again = interp.add(c) || again
                    notes.add("object ${c.name} is replaced: $w")
                }
            }
        if (again) continue
        g = gen(interp, np)
        g.offered = { it in offered }
        g.extended = extended.toMap()
        g.newMembers = newMembers.toSet()
        g.enteredProps = enteredAccessors
        val inherited = HashMap<IrSimpleFunction, ArrayList<Pair<IrClass, IrSimpleFunction>>>()
        if (newMembers.isNotEmpty() || others.parts.any { it.exports.newMembers.isNotEmpty() })
            for (c in own) if (c !in interp)
                for (d in c.declarations) for (f in
                    when (d) {
                        is IrProperty -> listOfNotNull(d.getter, d.setter)
                        is IrSimpleFunction -> listOf(d)
                        else -> emptyList()
                    }) if (f.real().modality != Modality.ABSTRACT)
                    for (o in f.allOverridden()) if (g.isNewMember(o) && !g.isNewMember(f.real()))
                        inherited.getOrPut(o) { ArrayList() }.add(c to f.real())
        g.inherited = inherited
        g.have = { it in offered }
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
        if (o["mode"] == "dev") {
            reload = HotReload(its, installed.slots, refresh)
            g.groupKeys = reload.keptKeys
            g.callFlags = reload.callFlags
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
        if (reload != null)
            for (i in changed) {
                val p =
                    staticProp(i) ?: (i.fn as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
                if (p?.getter?.movedLambda() != null) again = movedLambdas.add(p) || again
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
        for (x in extended.values) for (k in x.onlyInUpdate()) {
            val f = g.create(k)
            g.drain()
            if (t.bad(f) != null) again = stubborn.add(x.c) || again
        }
        // only now it is clear what changed
        reload
            ?.takeIf { !again }
            ?.let { r ->
                val different = (changed + fresh).toSet()
                again =
                    refresh.prepare(its, different, ::fits) {
                        others.parts.flatMap { it.reload } + r.items(different, { -1 }, emptyMap())
                    }
                movedLambdas += refresh.moved
            }
        if (!again) break
        Keys.isInterp = g::isInterp
    }
    val refreshed = if (reload == null) emptyList() else refresh.finish(its, changed)
    if (o["full"] != "1")
        for (at in
            (changed - refreshed.toSet() + fresh).map { it.owner } +
                interp +
                extended.keys +
                np) if (kept(at))
            errs.add(
                "${loc(at)}: ${(at as? IrDeclarationWithName)?.name ?: "this"} always stays native because of `keep`, so an update can neither change nor add it. Ship this in the next store build"
            )
    // the generated files hold 100 texts each, so one text less moves others to another file
    val generated = resources.values.mapTo(HashSet()) { it.p }
    fun onlyResources(f: IrFile) =
        f.declarations.filterIsInstance<IrProperty>().let { all ->
            all.any { it in generated } && all.all { it.isConst || it in generated }
        }
    val files = m.files.mapTo(HashSet()) { Keys.touch(it) }
    val gone = order.filterKeys { it.startsWith("touch:") && it !in files }
    // Hot reload first compares only the files that changed.
    if (o["subset"] == null)
        for ((file, old) in gone) for ((_, w) in s0.initDiff(old, emptyList()) { false }) errs.add(
            "${file.substringAfterLast('/')} is gone: $w. Keep it, or ship a new store build"
        )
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
    for (i in its) if (
        (i.fn as? IrSimpleFunction)?.correspondingPropertySymbol?.owner in enteredAccessors
    )
        add(i)
    // `x::class` in unchanged native code would show the bridge class of an object that exists
    // only in the patch
    val named =
        interp
            .filter { it.isDeclared() }
            .associate {
                val unordered = it.kind == ClassKind.ENUM_CLASS && !g.isOrdered(it)
                Keys.cls(it) to superNames(it) + if (unordered) setOf(UNORDERED) else emptySet()
            }
    // Native code casts to the old class what it takes out of a list. A parameter with the class
    // itself has another key instead.
    if (interp.isNotEmpty() || others.parts.any { it.classes.isNotEmpty() })
        for (i in its) if (i.fn?.isInline != true && usesReplaced(i, g)) {
            if (o["full"] != "1" && kept(i.owner))
                errs.add(
                    "${i.loc}: ${i.key} always stays native because of `keep`, but it uses a class that the update replaces. Ship this in the next store build"
                )
            else add(i)
        }
    // the code of an inline function belongs to its callers
    val looks =
        its.filter { it.fn?.isInline != true }.mapNotNull { i -> look(i, fns[i.key]?.first ?: -1) }
    for (l in looks) if (named.values.any(l::sees)) add(its.first { it.key == l.key })
    // static values computed from a changed one, so that they follow in a running app; at a
    // start they are computed again anyway
    val edited = changed.mapNotNullTo(HashSet()) { it.owner as? IrFunction }
    val affected by lazy { ReloadItem.affectedNames(others.parts) }
    fun changedCall(f: IrFunction): Boolean {
        if (!g.isOther(f)) return f in edited
        return (f.isInline && !others.isUnchanged(f)) || "fn:" + Keys.fn(f) in affected
    }
    val fresher = HashSet<IrProperty>(np)
    changed.forEach { i -> staticProp(i)?.let { fresher.add(it) } }
    var more = true
    while (more) {
        more = false
        for (i in its) {
            val p = staticProp(i) ?: continue
            if (p in fresher || !i.reinit()) continue
            val e = t.effect(i.e!!)
            if (
                e.reads.any { it in fresher } ||
                    e.readsOfOthers.any { it in others.fresher } ||
                    (reload != null &&
                        (e.calls.any(::changedCall) || e.defaultsOfOthers.any { it in affected }))
            ) {
                val old = if (kept(p)) "it always stays native because of `keep`" else e.impure
                if (old != null) {
                    notes.add(
                        "${p.name} was computed from a changed value and keeps its old value in a running app ($old)"
                    )
                    continue
                }
                if (i.why == null && add(i)) {
                    fresher.add(p)
                    more = true
                }
            } else
                t.mayRead(p, e, fresher)?.let {
                    notes.add(
                        "${p.name} may have been computed with the old ${it.name}, and then keeps its value in a running app"
                    )
                }
        }
    }
    if (refreshed.isNotEmpty()) {
        val problems = linkProblems(g, its, { it in offered }, roots = refreshed)
        val stuck = refreshed.filter { problems[it.g!!] != null }
        refresh
            .leaveStale(stuck) {
                others.parts.flatMap { it.reload } +
                    reload!!.items((changed + fresh).toSet(), { -1 }, emptyMap())
            }
            .forEach(::add)
    }
    val reallyChanged = (changed - refreshed.toSet() + fresh).toSet()
    // what no device ever takes from the installed app
    val fromUpdate = reallyChanged.toMutableSet()
    // A device compares the bodies of a universal update with what the plugin of its app wrote.
    val universal = !isOther && (installed.family != null || o["universal"] != null)
    val bodies = HashMap<Int, String>()
    val mustBeSame = LinkedHashMap<String, String>()
    val annotated by lazy { AnnotatedObjects(g, its) { it in offered }.makers() }
    if (universal) {
        if (installed.family == null)
            return refuse(
                listOf("this release has no link information. Rebuild it with the current plugin")
            )
        // A body unchanged on this machine may differ on the phone. Keep entries that the
        // safety checks forced even when their own hash did not change.
        for (i in its) {
            val (id, hash) = fns[i.key] ?: continue
            if (id !in installed.portable) continue
            if (i !in changed && i in annotated) {
                mustBeSame[i.key] = i.hash
                continue
            }
            if (i !in changed || i.hash != hash) bodies[id] = i.hash
            add(i)
        }
        // A class in this or another module may exist only in the update. A native
        // x::class would see its bridge, even when the body has the right hash.
        if (named.isNotEmpty() || others.parts.any { it.classes.isNotEmpty() })
            for (look in looks) {
                bodies.remove(look.id)
                changed.find { it.key == look.key }?.let(fromUpdate::add)
            }
    }
    o["also"]?.let { r ->
        val re = Regex(r)
        for (i in its) if (i.g != null && re.containsMatchIn(i.key)) {
            add(i)
            bodies.remove(i.id)
        }
    } // benchmark: unchanged functions that shall run interpreted
    if (reload == null) {
        // An update cannot make a reference that is equal to one of the installed app, but two of
        // its own are equal.
        val references =
            References(interp, { it.outerFile()?.module === m }, isApp = others.name == "")
        val open =
            its.filterTo(LinkedHashSet()) { i ->
                i.fn != null &&
                    i !in fromUpdate &&
                    (fns[i.key]?.first ?: -1) >= 0 &&
                    i.g != null &&
                    i.why == null &&
                    !kept(i.owner) &&
                    canComeAlong(i)
            }
        val stuck =
            references.unchanged(
                its.filter { it !in fromUpdate && it !in open && staticProp(it) !in np },
                its.filter { it.key in fns }.mapNotNull { it.fn },
                own,
                extended,
            )
        val more =
            references.partners(
                references.inUpdate(fromUpdate, np, extended.values),
                stuck,
                open,
            ) { group ->
                val problems = linkProblems(g, its, { it in offered }, roots = group.toList())
                group.all { problems[it.g!!] == null && it !in annotated }
            }
        for (i in more) {
            add(i)
            bodies.remove(i.id)
            fromUpdate += i
        }
    }
    refresh.forget(its)
    changed.sortBy { its.indexOf(it) }
    // nothing may be left out: every difference has to be in the patch, or the patch is refused
    for (i in changed) if (i.key in sync && i.g?.sync == false)
        errs.add(
            "${i.loc}: ${i.key} is no longer @Synchronized, but the installed app would still lock around it. Keep @Synchronized until the next store build"
        )
    for (i in changed) if (i.why != null)
        errs.add(changedCodeProblem("${i.loc}: ${i.key}", i.why!!))
    else if (i.id < 0)
        errs.add(
            "${i.loc}: ${i.key} changed, but the installed app has no entry for it. Keep this declaration unchanged and move the edit into an existing caller, or ship a new store build"
        )
    val keys = its.mapTo(HashSet()) { it.key }
    val alive =
        own.filter { it !in interp && it !in extended && it.kind != ClassKind.OBJECT }
            .associateBy { Keys.cls(it) }
    for (k in fns.keys) if (k !in keys && k.startsWith("init"))
        alive[k.substringAfter(k[4]).substringBeforeLast('.')]?.let {
            errs.add(
                "${loc(it)}: the initializer $k is gone, but its class was not replaced. Restore the initializer or remove it in the next store build"
            )
        }
    if (jvm && !clr && o["mode"] != "dev") {
        val annotations = Annotations(m.sources().filterNot(::skipFile), host)
        errs += annotations.problems(installed.annotations, interp::contains)
        val (errors, more) = annotations.changesSeen(installed.seen, interp::contains)
        errs += errors
        notes += more
    }
    val replaced = interp.filter { c -> shapes.containsKey(Keys.cls(c).dropLast(1)) }
    // A property that got its own getter or setter: the installed app has only the default one,
    // which nobody can enter. All callers changed, too, and call the new one directly.
    val direct =
        fresh
            .mapNotNull { it.fn as? IrSimpleFunction }
            .filter { it.correspondingPropertySymbol != null }
    val set = (changed.mapNotNull { it.fn } + direct).toSet()
    val exports = Exports(others.name, host.kotlinFqName.asString())
    val part = Part(installed, exports)
    part.isPatched = { _, f -> f in set }
    part.isDirect = { _, f -> f in direct }
    part.classes = named
    val state = ModuleState(this, m, host, classes, its, resources, prepared, jvm).hashes
    part.content =
        (installed.content.keys + state.keys).associateWith {
            Content(installed.content[it], state[it])
        }
    part.looks = looks
    val withMore = extended.values.filter { it.added.isNotEmpty() }.map { it.c }
    part.replaces = replaced.isNotEmpty() || withMore.isNotEmpty()
    if (savesEntries)
        part.saves = savedNames(interp.filter { it.isEnumClass } + replaced + withMore)
    part.texts = brought.patchTexts
    part.files = brought.patchFiles
    part.resources = filesForAll
    part.stateless = (ownAccessors + movedLambdas).mapTo(HashSet()) { "prop:" + Keys.prop(it) }
    if (reload != null) {
        // also the moved lambdas that are new, and the object for the first ones of a file. A
        // constant holds nothing that the next version could lose either.
        for (p in np) if (
            p.getter?.movedLambda() != null ||
                !p.isVar && p.backingField?.initializer?.expression?.constant() != null
        )
            part.stateless += "prop:" + Keys.prop(p)
        for (c in interp) if (c.holdsMovedLambdas()) part.stateless += "obj:" + Keys.cls(c)
    }
    fun isStatic(i: Item) =
        i.kind == "init" &&
            (i.params.isEmpty() || i.owner.parentClassOrNull?.kind == ClassKind.OBJECT)
    val initializers = changed.filter(::isStatic)
    for (i in if (reload == null) initializers else orderedInitializers(initializers, np, t)) {
        val f = i.owner as IrField
        val sf = ids["sf:" + Keys.fld(f)]
        if (i.reinit() && sf != null)
            part.reinit.add(Triple(i.id, sf, ids["gf:" + Keys.fld(f)] ?: -1))
        else
            notes.add(
                "${i.key} keeps its current value in a running app, the new initial value counts from the next start"
            )
    }
    val module = if (others.name == "") "" else others.name + " "
    for (i in changed) if (i.g != null && i.bad == null && i.id >= 0)
        part.entries.add(Entry(i.id, i.g!!, "$module${i.loc}: "))
    val exporter =
        Exporter(
            this,
            g,
            Hash(g, ::constKey),
            t,
            exports,
            direct = { it in set || "call:" + Keys.fn(it) !in ids },
        )
    if (others.name != "") exporter.addAll(m, host)
    forJava(g, Hash(g, ::constKey), t, m, host, direct = { false })?.let { part.moreForJava = it }
    if (contents().any(::isJava))
        part.changedForJava(others.parts)?.let {
            errs.add("$it changed, and ${javaIn(others.name)}")
        }
    newMembers.filter { it.isForOthers() }.mapTo(exports.newMembers) { Keys.fn(it) }
    fresher.filter { it.isForOthers() }.mapTo(exports.fresher) { Keys.prop(it) }
    part.versions = g.versions()
    reload?.let { r ->
        fun keepsValue(i: Item) =
            isStatic(i) &&
                (i.owner as IrField).let { f ->
                    f.correspondingPropertySymbol?.owner !in np &&
                        !(i.reinit() && ids["sf:" + Keys.fld(f)] != null)
                }
        fun keptFor(p: IrProperty) = keptBy(p)?.takeIf { !fits(it.moved) }
        val code = exporter.names.filterKeys { it.startsWith("default:") || it.startsWith("new:") }
        part.reload =
            r.items(
                (changed - refreshed.toSet() + fresh).toSet(),
                { fns[it.key]?.first ?: -1 },
                code.mapNotNull { (k, f) -> (f as? GFn)?.let { k to it } }.toMap(),
                reallyChanged,
                later = { later(it, fns[it.key] != null, ::keepsValue, ::keptFor) },
            )
        if (others.name.isNotEmpty() && others.parts.any { it.isCompileOnly })
            part.affectedUses = part.reload.flatMapTo(linkedSetOf()) { it.uses }.intersect(affected)
    }
    if (o["comparison"] != null) {
        val simple =
            listOf(
                    errs,
                    fresh,
                    extended.keys,
                    interp,
                    np,
                    newMembers,
                    direct,
                    part.versions,
                    part.reinit,
                    part.files,
                    part.texts,
                )
                .all { it.isEmpty() }
        val known = others.parts.none { it.isCompileOnly || it.isBroken || it.errors.isNotEmpty() }
        if (simple && known && keepRe == null && its.all { it.key in fns }) {
            val state = DevState.capture(this, m, part, its, bodies, mustBeSame, t)
            if (state?.save(this, part, exporter.names, g) == true) return
        }
        if (o["subset"] != null) return
    }
    val rep =
        StringBuilder(
            "changed ${changed.size}, new ${fresh.size}, extended classes ${extended.size}, replaced classes ${replaced.size}, new classes ${interp.size - replaced.size}, new/changed static properties ${np.size}"
        )
    val head = rep.length
    rep.append('\n')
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
    for (x in carried) if (x.isText) rep.append("  text ${x.p.name}\n")
    for (x in brought.patchFiles) rep.append(
        if (x.isRemoved) "  - file ${x.label}\n" else "  file ${x.label}, ${x.content.size} bytes\n"
    )
    if (jvm && !clr && reload == null)
        notes +=
            NotInUpdate(interp, extended, isAndroid) { savesEntries && g.isSerializable(it) }
                .notes(own, m.sources().filterNot(::skipFile))
    val (warnings, minor) =
        if (reload != null) emptyList<String>() to emptyList()
        else {
            val references =
                References(interp, { it.outerFile()?.module === m }, isApp = others.name == "")
            val inUpdate = references.inUpdate(fromUpdate, np, extended.values)
            if (inUpdate.isEmpty()) emptyList<String>() to emptyList()
            else
                unequal(
                    inUpdate,
                    references.unchanged(
                        its.filter { it !in fromUpdate && staticProp(it) !in np },
                        its.filter { it.key in fns }.mapNotNull { it.fn },
                        own,
                        extended,
                    ),
                )
        }
    for (x in notes + minor) rep.append("  note: $x\n")
    for (x in warnings) rep.append("  warning: $x\n")
    if (others.name != "") {
        for (e in errs) rep.append("  REFUSED $e\n")
        o["report"]?.let { File(it).writeText(rep.toString()) }
        part.errors = errs.map { "${others.name} $it" }
        part.report = rep.toString()
        val onlyInUpdate = exports.functions.filterValues { it.sig == Gen.PATCH_ONLY }.keys
        PartFile.write(
            File(o["out"]!!),
            part,
            exporter.names,
            set.mapTo(HashSet()) { Keys.fn(it) },
            direct.mapTo(HashSet(onlyInUpdate)) { Keys.fn(it) },
            g::codeOf,
        )
        return
    }
    others.parts.flatMapTo(errs) { it.errors }
    val parts = neighborsOf(part, others.parts, errs, contents().any(::isJava))
    val clashes = Clashes(listOf(part) + others.parts.filter { !it.isCompileOnly })
    errs += clashes.changes()
    val l = Link(g, part, parts)
    l.debugNames = o["names"] != "false"
    // the developer sees the build, and an incremental one keeps the code of unchanged files
    l.hasLines = l.debugNames && reload == null
    l.throughApp = reload != null || universal
    l.refusesAnnotated = o["mode"] != "dev"
    if (universal) l.universal = UniversalWriter(installed, bodies, fresh, mustBeSame)
    l.doubled = clashes.installed
    l.mixed = clashes.mixed
    val bytes = l.write(o["label"] ?: "patch")
    errs.addAll(l.errors)
    rep.insert(head, ", functions in patch ${l.fns.size}, bytes ${bytes.size}")
    for (p in others.parts) if (p.isChanged) rep.append("module ${p.exports.name}: ${p.report}")
    rep.append(Later.report(listOf(part) + others.parts))
    for (e in errs) rep.append("  REFUSED $e\n")
    o["report"]?.let { File(it).writeText(rep.toString() + l.dump()) }
    if (errs.isNotEmpty()) return refuse(errs)
    File(o["out"]!!).writeBytes(bytes)
    info("patch: " + rep)
}

/**
 * For a full patch: the installed app still starts its own files and objects, and the functions
 * that it calls there are those of the patch. So an effect would come twice. Only the init blocks
 * of objects are replaced as well.
 */
private fun OverdubExtension.startsTwice(
    installed: Map<String, List<String>>,
    m: IrModuleFragment,
    classes: List<IrClass>,
    safety: Safety,
): List<String> {
    val places =
        m.files.associate { Keys.touch(it) to it.declarations } +
            classes
                .filter { it.kind == ClassKind.OBJECT }
                .associate { Keys.cls(it).removeSuffix("'") to it.declarations }
    return installed.mapNotNull { (place, old) ->
        val now = safety.seq(places[place].orEmpty()).associateBy { it.name }
        val isFile = place.startsWith("touch:")
        val start =
            old.find {
                val e = now[it.drop(1)]
                val isReplaced = !isFile && it.drop(1) == "{}"
                (it[0] == '!' || e?.tag == "!") && !isReplaced && (e == null || !kept(e.decl))
            } ?: return@mapNotNull null
        val name = start.drop(1)
        val at = now[name]?.let { loc(it.decl) } ?: place.substringAfterLast('/')
        val what =
            if (name == "{}") "an init block"
            else "the start value of ${name.substringAfterLast('/').substringAfterLast('.')}"
        "$at: $what has an effect, and a full patch would repeat it. Use a normal patch or ship a new store build"
    }
}

/**
 * The code compiles, but the change needs a store release. With the option `refused` that is not an
 * error of the compiler: the build finds the reasons in this file, one in each line. A module that
 * does not start the app passes them on, so that all of them are in one place.
 */
internal fun OverdubExtension.refuse(installed: Manifest, reasons: Collection<String>) {
    val out = File(o["out"]!!)
    if (others.name != "") {
        val part = Part(installed, Exports(others.name, o["host"]!!))
        part.isBroken = true
        part.errors = reasons.map { "${others.name} $it" }
        return PartFile.write(out, part, emptyMap(), emptySet(), emptySet()) { error("no code") }
    }
    out.delete()
    val file = o["refused"]
    if (file == null)
        log.report(
            CompilerMessageSeverity.ERROR,
            "[overdub] patch refused:\n" + reasons.joinToString("\n"),
        )
    else File(file).writeText(reasons.joinToString("") { it.lines().joinToString(" ") + "\n" })
}

/** In a running app every field already has a value. Refresh its dependencies before reading it. */
private fun orderedInitializers(
    items: List<Item>,
    newProperties: Set<IrProperty>,
    safety: Safety,
): List<Item> {
    val fields =
        items
            .filter { it.reinit() }
            .associateBy { (it.owner as IrField).correspondingPropertySymbol!!.owner }
    // A new property computes its value on first use. Follow its reads, but only existing
    // fields have a setter in the installed app.
    val order =
        dependencyOrder(fields.keys) { property ->
            val init = property.backingField?.initializer?.expression
            if (init == null) emptyList()
            else safety.effect(init).reads.filter { it in fields || it in newProperties }
        }
    return order.mapNotNull(fields::get) + items.filterNot { it.reinit() }
}

/**
 * The [modules] that the update can change, with their places in the installed app. What it cannot
 * change must not be different.
 *
 * @param hasJava whether the module that starts the app has Java code
 */
internal fun neighborsOf(
    own: Part,
    modules: List<Part>,
    errs: MutableCollection<String>,
    hasJava: Boolean = false,
): List<Part> {
    val places = own.installed.uses.keys.withIndex().associate { (i, name) -> name to i + 1 }
    for (p in modules) if (p.exports.name !in places) p.leaveStale()
    val withJava =
        modules.filter { it.installed.contents.any(::isJava) } +
            listOfNotNull(own.takeIf { hasJava })
    for (p in modules) {
        if (p.isCompileOnly) continue
        val name = p.exports.name
        val place = places[name]
        if (place != null && (!p.isBroken || p.installed.hostId != "")) {
            p.number = place
            if (own.installed.uses[name] != p.installed.hostId)
                errs.add(
                    "the release has another build of the module '$name' than the installed app. Restore the files of this release"
                )
        } else if (p.isChanged)
            errs.add(
                if (place != null)
                    "the release has no files of the module '$name'. Restore the files of this release"
                else if (name in own.installed.cutOff)
                    "the module '$name' changed${p.changes()}, but the app only uses it through a module without the plugin. Apply the plugin at.quickme.overdub there, too, or let the app depend on '$name', and make a new store build"
                else
                    "the module '$name' is new in the app or did not have the plugin in the store build. Ship it with the next store build"
            )
        val java = withJava.filter { it.installed.knows(name) }
        if (p.isBroken || p.users.isEmpty() && java.isEmpty()) continue
        val outside = changedOutside(p.shipped, p.exports, (modules - p).map { it.exports })
        if (p.users.isNotEmpty() && outside != null)
            errs.add(
                "the module '$name' changed $outside, and ${p.users.joinToString { if ("'" in it) it else "'$it'" }} uses this module without the plugin and would keep the old version. Apply the plugin at.quickme.overdub there, too, and make a new store build"
            )
        val changed = p.changedForJava(modules - p + own) ?: continue
        for (user in java) errs.add(
            "the module '$name' changed $changed, and ${javaIn(user.exports.name)}"
        )
    }
    for (name in places.keys - modules.map { it.exports.name }.toSet()) errs.add(
        "the module '$name' of the installed app is missing in this build. Keep it as a dependency until the next store build"
    )
    return modules.filter { it.exports.name in places }
}

/**
 * Whether an update may have its own version of [i] although nothing in it has changed. An app
 * calls its `main` before it loads the update.
 */
private fun canComeAlong(i: Item) =
    i.fn?.let { anon(it.returnType) || it.parent is IrFile && it.name.asString() == "main" } != true

private fun javaIn(module: String) =
    "Java code in the module ${if (module == "") "that starts the app" else "'$module'"} would keep the old version. An update cannot change Java code: undo the change or ship it with the next store build"

/**
 * Files of a module that does not start the app, such as Java sources. For the one that starts it,
 * the build compares them together with the libraries. Hot reload leaves them as they are.
 */
private fun OverdubExtension.changedFiles(installed: Manifest): List<String> {
    if (others.name == "" || o["mode"] != "patch") return emptyList()
    fun name(line: String) = line.substringBeforeLast("'") + "'"
    val old = installed.contents.associateBy(::name)
    val now = contents().associateBy(::name)
    return (old.keys + now.keys).sorted().mapNotNull {
        val what =
            when {
                it !in old -> "is new"
                it !in now -> "was removed"
                old[it] != now[it] -> "has other content"
                else -> return@mapNotNull null
            }
        "files changed since the store build: $it $what"
    }
}

private fun IrClass.isDeclared() = kind != ClassKind.ANNOTATION_CLASS

/**
 * Whether [i] has values of a class that the update replaces. The code of an inline function and
 * the default values that a call leaves out run in the caller or from there, so they count, too.
 */
private fun usesReplaced(i: Item, g: Gen): Boolean {
    var found = false
    val inside = HashSet<IrElement>()
    fun isReplaced(t: IrType): Boolean {
        val c = t.classOrNull?.owner ?: return false
        return (g.isInterp(c) && !c.isInsideCode()) ||
            (t.isArray() &&
                (t as IrSimpleType).arguments.single().typeOrNull?.let(::isReplaced) == true)
    }
    fun mentions(t: IrType): Boolean =
        isReplaced(t) ||
            (t as? IrSimpleType)?.arguments.orEmpty().any { it.typeOrNull?.let(::mentions) == true }
    (i.fn ?: i.e)!!.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (!found) element.acceptChildrenVoid(this)
            }

            override fun visitExpression(expression: IrExpression) {
                if (isReplaced(expression.type)) found = true
                super.visitExpression(expression)
            }

            override fun visitValueParameter(declaration: IrValueParameter) {
                if (isReplaced(declaration.type)) found = true
                super.visitValueParameter(declaration)
            }

            private fun lookInto(code: IrElement) {
                if (inside.add(code)) code.acceptVoid(this)
            }

            override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                val f = expression.symbol.owner
                val left = f.parameters.indices.filter { expression.arguments[it] == null }
                left.mapNotNull { g.defaultOf(f, it) }.forEach(::lookInto)
                if (f.isInline) f.body?.let(::lookInto)
                // Nobody sees this code in another module.
                val isHidden = g.isOther(f) && (f.isInline || left.isNotEmpty())
                if (isHidden && f.parameters.any { mentions(it.type) }) found = true
                super.visitFunctionAccess(expression)
            }
        }
    )
    return found
}

/** Set if [i] contains `x::class`, see [Look]. */
private fun look(i: Item, id: Int): Look? {
    val types = LinkedHashSet<String>()
    (i.fn ?: i.e)!!.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                element.acceptChildrenVoid(this)
            }

            override fun visitGetClass(expression: IrGetClass) {
                val c = expression.argument.type.classOrNull?.owner
                types.add(if (c == null || c.isAny()) Look.ANY else c.kotlinFqName.asString())
                super.visitGetClass(expression)
            }

            // `x is Enum<*>` does not find the entries of the update
            override fun visitTypeOperator(expression: IrTypeOperatorCall) {
                expression.typeOperand.missingEnums(expression.argument.type)?.let(types::add)
                super.visitTypeOperator(expression)
            }
        }
    )
    return if (types.isEmpty()) null else Look(i.key, id, i.g, i.why, types)
}

private fun IrSimpleFunction.isConstGetter() =
    isDefaultAccessor() && correspondingPropertySymbol?.owner?.isConst == true
