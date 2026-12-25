@file:OptIn(
    org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class,
    org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class,
    MessageCollectorAccess::class,
)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.ComposeFiles
import at.quickme.overdub.compiler.Item
import at.quickme.overdub.compiler.Member
import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.Extended
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.create
import at.quickme.overdub.compiler.codegen.creation
import at.quickme.overdub.compiler.codegen.delegation
import at.quickme.overdub.compiler.codegen.instanceFields
import at.quickme.overdub.compiler.codegen.isAny
import at.quickme.overdub.compiler.codegen.isDefaultAccessor
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.loc
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.real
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
    val installed = InstalledResources()
    val ids = HashMap<String, Int>()
    val bm = HashMap<String, Int>()
    val fns = HashMap<String, Pair<Int, String>>()
    val shapes = HashMap<String, String>()
    val props = HashMap<String, String>()
    val order = HashMap<String, List<String>>()
    val slots = HashMap<String, InstalledSlots>()
    val sync = HashSet<String>()
    val bases = HashMap<String, String>()
    val fields = HashMap<String, String>()
    val delegations = HashMap<String, String>()
    val olds = HashMap<String, HashMap<String, Member>>()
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
            "R" -> installed.accessors[p[2]] = p[1] to p[3]
            "U" -> installed.files[p[2]] = p[1]
            "M" -> sync.add(p[1])
            "G" -> bases[p[2]] = p[1]
            "E" -> olds.getOrPut(p[1]) { HashMap() }[p[3]] = Member(p[2], p.drop(4))
            "J" -> fields[p[2]] = p[1]
            "K" -> delegations[p[2]] = p[1]
            "O" -> order[p[1]] = p[2].split(';').filter { it.isNotEmpty() }
            "S" -> slots[p[4]] = installedSlots(p)
            // An older version of Overdub wrote only the letter. See `built` below.
            "T" -> p.getOrNull(1)?.let(installed.takes::add)
            "V" -> built = p.drop(1).joinToString("\t")
        }
    }
    if (built != "" && built != toolchain) {
        val app = built.replace('\t', ' ')
        val now = toolchain.replace('\t', ' ')
        return refuse(
            listOf("the installed app was built with another toolchain. App: $app, now: $now")
        )
    }
    val tm = HashMap<String, IrSimpleFunction>()
    fun gen(a: Set<IrClass>, b: Set<IrProperty>) =
        Gen(jvm, m, a, b, tm, rt, pluginContext.irBuiltIns).also {
            it.refs = refs(pluginContext)
        }
    gen(emptySet(), emptySet()).let { x -> for (t in templates) tm[x.tkey(t)] = t }
    findGlued(m, host)
    // The code of a resource points into files of the installed app, so a patch has to carry those
    // that are new or changed.
    val resources = resources(m, Safety(gen(emptySet(), emptySet()), ::constKey))
    val full = o["full"] == "1"
    val prepared = ComposeFiles(o["resources"], m)
    val brought = Resources(m, resources, installed, prepared, pluginContext, full)
    if (brought.problems.isNotEmpty()) return refuse(brought.problems)
    val carried = brought.carried
    val notes = LinkedHashSet(brought.notes)
    if (full) {
        val x = FullSwap(this, m, classes, host, tm, rt, jvm, pluginContext) { it in ids }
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
        l.texts = brought.patchTexts
        l.files = brought.patchFiles
        val lc = java.util.IdentityHashMap<GFn, String>()
        for (i in x.its) i.g?.let { lc[it] = i.loc + ": " }
        l.where = { lc[it] ?: "" }
        val bytes = l.write(hostId, o["label"] ?: "patch", en)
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
    fun isOwn(d: IrDeclaration) = d.outerFile()?.module === m
    val errs = LinkedHashSet<String>()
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
                        !(it.name.asString().endsWith("\$stableprop") && Keys.prop(it) in props) &&
                        // A running app would keep the value that an accessor has already loaded.
                        (it in anonNp ||
                            it in ownAccessors ||
                            it in movedLambdas ||
                            props[Keys.prop(it)] != staticSig(it))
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
        g.enteredProps = enteredAccessors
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
        if (o["mode"] == "dev") {
            reload = HotReload(g, its, slots) { s0.text(it) }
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
                // the getter of a moved lambda, or a property that starts with one
                val static = staticProp(i)?.takeIf { !it.isVar && !it.isDelegated }
                val start = static?.backingField?.initializer?.expression as? IrCall
                val getter = (i.fn ?: start?.symbol?.owner) as? IrSimpleFunction
                if (getter?.movedLambda() == null) continue
                (static ?: getter.correspondingPropertySymbol?.owner)?.let {
                    again = movedLambdas.add(it) || again
                }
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
    for (i in its) if (
        (i.fn as? IrSimpleFunction)?.correspondingPropertySymbol?.owner in enteredAccessors
    )
        add(i)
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
                        if (c == null || c.isAny() || named.any { it.isSubclassOf(c) }) hit = true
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
    l.stateless = (ownAccessors + movedLambdas).mapTo(HashSet()) { "prop:" + Keys.prop(it) }
    if (reload != null) {
        // also the moved lambdas that are new, and the object for the first ones of a file
        for (p in np) if (p.getter?.movedLambda() != null) l.stateless += "prop:" + Keys.prop(p)
        for (c in interp) if (c.holdsMovedLambdas()) l.stateless += "obj:" + Keys.cls(c)
    }
    l.replaces = replaced.isNotEmpty() || extended.values.any { it.added.isNotEmpty() }
    l.texts = brought.patchTexts
    l.files = brought.patchFiles
    reload?.let { r ->
        l.throughApp = true
        l.groups = r.dirty((changed + fresh).toSet()) { fns[it.key]?.first ?: -1 }
    }
    val lc = java.util.IdentityHashMap<GFn, String>()
    for (i in changed) i.g?.let { lc[it] = i.loc + ": " }
    l.where = { lc[it] ?: "" }
    for (i in changed) if (
        i.kind == "init" &&
            (i.params.isEmpty() || i.owner.parentClassOrNull?.kind == ClassKind.OBJECT)
    ) {
        val f = i.owner as IrField
        val sf = ids["sf:" + Keys.fld(f)]
        if (i.reinit() && sf != null) l.reinit.add(Triple(i.id, sf, ids["gf:" + Keys.fld(f)] ?: -1))
        else
            notes.add(
                "${i.key} keeps its current value in a running app, the new initial value counts from the next start"
            )
    }
    val bytes =
        l.write(
            hostId,
            o["label"] ?: "patch",
            changed.filter { it.g != null && it.bad == null && it.id >= 0 }.map { it.id to it.g!! },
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
    for (x in carried) if (x.isText) rep.append("  text ${x.p.name}\n")
    for (x in brought.patchFiles) rep.append(
        if (x.isRemoved) "  - file ${x.label}\n" else "  file ${x.label}, ${x.content.size} bytes\n"
    )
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

/**
 * The code compiles, but the change needs a store release. With the option `refused` that is not an
 * error of the compiler: the build finds the reasons in this file, one in each line.
 */
private fun OverdubExtension.refuse(reasons: Collection<String>) {
    File(o["out"]!!).delete()
    val file = o["refused"]
    if (file == null)
        log.report(
            CompilerMessageSeverity.ERROR,
            "[overdub] patch refused:\n" + reasons.joinToString("\n"),
        )
    else File(file).writeText(reasons.joinToString("") { it.lines().joinToString(" ") + "\n" })
}

private fun installedSlots(line: List<String>) =
    InstalledSlots(
        line[2].split(',').map(String::toInt),
        line[1],
        line[3]
            .split(',')
            .filter { it.isNotEmpty() }
            .associate { it.substringBefore('=').toInt() to it.substringAfter('=').toInt() },
    )

private fun IrSimpleFunction.isConstGetter() =
    isDefaultAccessor() && correspondingPropertySymbol?.owner?.isConst == true
