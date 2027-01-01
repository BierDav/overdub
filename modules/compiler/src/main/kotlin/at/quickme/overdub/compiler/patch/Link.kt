@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.ModuleState
import at.quickme.overdub.compiler.codegen.Callee
import at.quickme.overdub.compiler.codegen.Ext
import at.quickme.overdub.compiler.codegen.Fix
import at.quickme.overdub.compiler.codegen.FnGen
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.isOverridable
import at.quickme.overdub.compiler.codegen.loc
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.codegen.virtual
import at.quickme.overdub.compiler.format.UpdateWriter
import at.quickme.overdub.compiler.parts.Entry
import at.quickme.overdub.compiler.parts.Part
import at.quickme.overdub.compiler.parts.Version
import at.quickme.overdub.op.Op
import java.util.IdentityHashMap
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*

/**
 * Puts an update together: the code of [own], the module that starts the app, and that of the
 * [others].
 */
internal class Link(
    private val g: Gen?,
    private val own: Part,
    private val others: List<Part> = emptyList(),
) {
    private val parts = listOf(own) + others
    val fns = ArrayList<GFn>()
    val classes = ArrayList<GCls>()
    val statics = ArrayList<GStatic>()
    val strs = LinkedHashMap<String, Int>()
    val longs = LinkedHashMap<Long, Int>()
    val keys = LinkedHashMap<String, Int>()
    val errors = LinkedHashSet<String>()

    /** A changed function can be reached from another entry before its own turn comes. */
    private val places = IdentityHashMap<GFn, Pair<Part, String>>()
    private val path = ArrayList<GFn>()
    private val cur: String
        get() = path.asReversed().firstNotNullOfOrNull { places[it]?.second }.orEmpty()

    // Index declarations only on a refusal. A new helper can be in a different file from
    // the changed entry that led to it. Other modules send locations for entries only.
    private val declarations by lazy {
        buildMap {
            // Linking the kept parts again has no declarations. Its refusals lead to a full build.
            if (g == null) return@buildMap
            for ((d, f) in g.appFns) put(f, d)
            for ((d, f) in g.methodFns) if (d is IrFunction) put(f, d)
        }
    }

    private fun where(f: GFn): String {
        val p = f.part ?: own
        val start = path.indexOfLast { it in places }.coerceAtLeast(0)
        val entry = places[path[start]]
        val place =
            declarations[f]?.let(::loc)?.takeUnless { it == "?" }?.let { "$it: " }
                ?: when {
                    entry?.first === p -> entry.second
                    p === own -> ""
                    else -> p.exports.name + " "
                }
        val callers = path.subList(start, path.lastIndex)
        fun name(x: GFn) =
            x.name.substringBefore('(').substringAfterLast('/').substringAfterLast('.')
        val via =
            if (callers.size <= 3) callers.map(::name)
            else listOf(name(callers.first()), "…", name(callers.last()))
        return place + via.joinToString("") { "$it -> " } + f.name
    }

    private fun s(x: String) = strs.getOrPut(x) { strs.size }

    /**
     * Hot reload: calls of functions that the app has go through the app, so that code of an old
     * update, such as a click handler, finds the version of the newest one.
     */
    var throughApp = false
    var universal: UniversalWriter? = null

    /** Whether an object that would lose its annotations is an error, see [GCls.annotated]. */
    var refusesAnnotated = false

    // ---- references to other modules
    private val linked = HashMap<String, Any>()

    private fun named(module: String) = others.firstOrNull { it.exports.name == module }

    /** What stands behind a name. Without a module in it, it is a class or a member of one. */
    private fun find(x: Ext): Any? {
        linked[x.name]?.let {
            return it
        }
        val module = Keys.moduleOf(x.name) ?: return others.firstNotNullOfOrNull { it.find(x.name) }
        return named(module)?.find?.invoke(Keys.inside(x.name))
    }

    private fun real(f: GFn): GFn {
        val x = f.ext ?: return f
        (find(x) as GFn?)?.let {
            return it
        }
        val r = GFn(f.name, f.pk, f.ret, f.suspend)
        linked[x.name] = r
        if (x.name.startsWith("virtual:")) {
            // the most special version first, and a class before the default of its interface
            val versions =
                parts
                    .flatMap { it.versions }
                    .filter { it.member == x.name }
                    .sortedWith(
                        compareBy<Version> { it.ofInterface }
                            .thenByDescending { it.depth }
                            .thenBy { it.cls.orEmpty() }
                    )
            for (v in versions) v.code.part?.let { asked["is:" + v.cls] = it }
            FnGen(checkNotNull(g), r, r, null, null).virtual(f, versions)
        } else r.bad = "the module of ${f.name} does not have it"
        return r
    }

    private fun real(c: GCls): GCls {
        val x = c.ext ?: return c
        return find(x) as GCls?
            ?: GCls(c.name, null).also {
                errors.add("$cur${c.name}: its module does not have it")
                linked[x.name] = it
            }
    }

    private fun real(s: GStatic): GStatic {
        val x = s.ext ?: return s
        return find(x) as GStatic?
            ?: GStatic(s.key).also {
                it.init = GFn(s.key, emptyList(), 0, false)
                it.init!!.bad = "its module does not have it"
                linked[x.name] = it
            }
    }

    /**
     * The number of a native function. Those for libraries and classes are the same in all modules,
     * so any will do.
     */
    private fun native(key: String, home: Part): Int? {
        if (Keys.isOwn(key)) return reach(home, key)
        Keys.moduleOf(key)?.let(::named)?.let { p ->
            val own = Keys.inside(key)
            if (p.offers(own))
                reach(p, own)?.let {
                    return it
                }
        }
        val at = asked[key] ?: home
        return (listOf(at) + parts).firstNotNullOfOrNull { p ->
            if (p === at || p.offers(key)) reach(p, key) else null
        }
    }

    /** A place in the code that needs a bridge class. */
    private inner class BridgeUse(val f: GFn, val fix: Fix) {
        val key = fix.v as String
        val home = f.part ?: own
        val where = where(f)
        val place = cur

        fun isIn(p: Part) = (p === home || p.offers(key)) && key in p.installed.natives
    }

    /** By [GCls.bridgeOwner]. */
    private val bridges = LinkedHashMap<String, MutableList<BridgeUse>>()

    /** Takes everything that code does with the bridge class of an object from one module. */
    private fun linkBridges() {
        for (uses in bridges.values) {
            val (known, unknown) = uses.partition { u -> parts.any(u::isIn) }
            for (u in unknown) errors.add("${u.where}: ${missing(u.key, u.home)}")
            val needsObject = known.filter { !it.key.startsWith("bridge:") }
            val all = parts.firstOrNull { p -> known.all { it.isIn(p) } }
            if (all == null && needsObject.isNotEmpty()) {
                val keys = known.map { it.key }.distinct().joinToString()
                // the other modules do not say where their code is
                val uses = needsObject + known
                val use = uses.firstOrNull { it.home === own } ?: uses[0]
                errors.add(
                    "${use.where}: the installed app has what this needs from the base class only in different modules, which do not work together: $keys. Ship this change in the next store build"
                )
            } else
                for (u in known) u.f.code[u.fix.pos] =
                    reach(all ?: parts.first(u::isIn), u.key, u.place) ?: 0
        }
    }

    /**
     * Classes that two modules of the installed app have, with those modules. The JVM has loaded
     * the one of the other module, perhaps, and that has no entry points of this one.
     */
    var doubled: Map<String, String> = emptyMap()

    /** See [at.quickme.overdub.compiler.parts.Clashes.mixed]. */
    var mixed: Map<String, String> = emptyMap()

    private val mixedNames by lazy {
        mixed.map { (name, why) -> Regex("(?<![\\w.])${Regex.escape(name)}(?!\\w)") to why }
    }

    private fun reach(p: Part, key: String, at: String = cur): Int? {
        val id = p.installed.natives[key] ?: return null
        val clash =
            p.installed.placeOf(id)?.let { doubled[ModuleState.inApp(it)] }
                ?: mixedNames.firstOrNull { (name, _) -> name.containsMatchIn(key) }?.second
        clash?.let {
            errors.add(
                "$at$it, and the installed app has only one of them. The update cannot tell which one, and it needs $key. Rename the other one, and make a new store build"
            )
        }
        return p.at(id)
    }

    /** The modules of the classes that the calls of new members ask for. */
    private val asked = HashMap<String, Part>()

    private fun missing(key: String, home: Part): String {
        if (key.startsWith("call:at.quickme.overdub.OverdubHost.<get-publicKeys>"))
            return "OverdubApp.publicKeys: the installed app cannot say which keys it has. For OverdubApp.publicKeys and OverdubApp.start, build the update with the overdub { publicKeys } of its store build. Everything else that reads them needs a new store build"
        if (key.startsWith("is:kotlin.Array<"))
            return "the installed app has no check for ${key.removePrefix("is:")}. Use an Array<*> and check its elements"
        val module = if (home === own) "" else " of '${home.exports.name}'"
        val api = if (home === own) g?.libraryEntry(key) else null
        val fix =
            when {
                api != null -> "try overdub { api.add(\"$api\") } in the next store build"
                key.startsWith("call:") || key.startsWith("new:") ->
                    "include this exact call in the next store build$module"
                else -> "ship this change in the next store build$module"
            }
        return "native API not in this app build: $key. Use an API already in this release or $fix"
    }

    /** Sets the target of a call of a function of the app. */
    private fun call(f: GFn, x: Fix) {
        val home = f.part ?: own
        val ir = x.v as? IrFunction
        val c =
            x.v as? Callee
                ?: Callee(Keys.fn(ir!!), false, ir.isInline && ir.body != null, ir.isOverridable())
        val key = Keys.inside(c.key)
        val to =
            if (!c.other) home
            else
                Keys.moduleOf(c.key).let { module ->
                    if (module != null) named(module)
                    else others.firstOrNull { key in it.exports.functions }
                } ?: home
        val patched = to.isPatched(key, ir) && !c.overridable && !throughApp
        if (!c.inline && !patched && !to.isDirect(key, ir))
            reach(to, "call:$key")?.let {
                if (to === own && !c.overridable) universal?.direct(f, x.pos, x.opPos, key)
                f.code[x.pos] = it
                return
            }
        f.code[x.opPos] = if (f.code[x.opPos] == Op.CALNS) Op.CALIS else Op.CALI
        val code =
            try {
                if (ir != null) checkNotNull(g).function(ir).also { g.drain() }
                else c.code ?: to.find("fn:$key") as GFn?
            } catch (e: Unsupported) {
                errors.add("${where(f)} -> ${ir!!.name}: ${e.message}")
                f.code[x.pos] = 0
                return
            }
        if (code == null) errors.add("${where(f)}: no thunk for ${c.key}")
        f.code[x.pos] = if (code == null) 0 else fn(code)
    }

    fun fn(f0: GFn, entry: Boolean = false): Int {
        val f = real(f0)
        if (!entry) universal?.required?.add(f)
        if (f.id >= 0) return f.id
        path.add(f)
        link(f)
        path.removeAt(path.lastIndex)
        return f.id
    }

    private fun link(f: GFn) {
        f.id = fns.size
        fns.add(f)
        (f.bad ?: f.lacks)?.let { why ->
            errors.add(if (f in places) changedCodeProblem(where(f), why) else "${where(f)}: $why")
            return
        }
        if (f.n == 0) {
            errors.add("${where(f)}: not compiled")
            return
        }
        for ((pos, key) in f.groupKeys) f.code[pos] = key
        for ((pos, call) in f.callFlags) {
            val both = call.toLong() shl 32 or (f.code[pos].toLong() and 0xffffffffL)
            f.code[pos - 2] = Op.LDF
            f.code[pos] = longs.getOrPut(both) { longs.size }
        }
        for (x in f.fixes) if (x.kind == 'F') call(f, x)
        else
            f.code[x.pos] =
                when (x.kind) {
                    'N' ->
                        if (x.owner != null) {
                            bridges.getOrPut(x.owner!!) { ArrayList() } += BridgeUse(f, x)
                            0
                        } else
                            native(x.v as String, f.part ?: own)
                                ?: run {
                                    errors.add("${where(f)}: ${missing(x.v, f.part ?: own)}")
                                    0
                                }
                    'I' -> fn(x.v as GFn)
                    'S' -> s(x.v as String)
                    'L' -> longs.getOrPut(x.v as Long) { longs.size }
                    'C' -> cls(x.v as GCls)
                    'V' -> st(x.v as GStatic)
                    'K' -> keys.getOrPut(x.v as String) { keys.size }
                    else -> error("fix")
                }
    }

    fun cls(c0: GCls): Int {
        val c = real(c0)
        if (c.id >= 0) return c.id
        c.sup?.let { cls(it) }
        for (i in c.ifaces) cls(i)
        if (c.id >= 0) return c.id
        c.id = classes.size
        classes.add(c)
        if (refusesAnnotated) c.annotated?.let(errors::add)
        for ((k, m) in c.methods) {
            keys.getOrPut(k) { keys.size }
            fn(m)
        }
        for (m in c.bridge.values) fn(m)
        return c.id
    }

    fun st(s0: GStatic): Int {
        val s = real(s0)
        if (s.id >= 0) return s.id
        s.id = statics.size
        statics.add(s)
        fn(s.init!!)
        return s.id
    }

    /** Numbers of an overridable member in every module that has a bridge class with it. */
    private fun members(key: String) = parts.mapNotNull { p ->
        p.installed.members[key]?.let(p::at)
    }

    /**
     * Native code with `x::class` that could meet an object of a class that another module has only
     * in the update.
     */
    private fun looks(): List<Pair<Part, Entry>> = parts.flatMap { p ->
        val classes = parts.filter { it !== p }.flatMap { it.classes.values }
        val known = p.entries.mapTo(HashSet()) { it.id }
        p.looks
            .filter { l -> l.id !in known && classes.any(l::sees) }
            .mapNotNull { l ->
                if (l.why != null || l.code == null || l.id < 0) {
                    errors.add(
                        "${l.key} asks for the class of an object that may exist only in the update, but cannot be translated: ${l.why ?: "the installed app has no entry for it"}"
                    )
                    null
                } else p to Entry(l.id, l.code, l.key + ": ")
            }
    }

    /** What the update says about itself, see [Op]. */
    private fun flags(): Int {
        val hasOwn =
            classes.any { it.isDeclared && "obj:" + it.name !in (it.part ?: own).stateless } ||
                statics.any {
                    !it.key.startsWith("touch:") && it.key !in (it.init!!.part ?: own).stateless
                }
        return (if (parts.any { it.replaces }) Op.REPLACES else 0) or
            (if (hasOwn) Op.HAS_OWN else 0) or
            (if (own.installed.uses.isNotEmpty()) Op.HAS_PARTS else 0) or
            (if (parts.any { it.saves.isNotEmpty() }) Op.SAVES else 0)
    }

    /** For [Op.SAVES]. Each enum has one value with all its entries, see `enumStatic`. */
    private fun saved(): String? {
        val names = parts.flatMap { it.saves }.sorted()
        if (names.isEmpty()) return null
        val enums =
            statics
                .filter { it.key.startsWith("enum:") }
                .map { "${it.id} ${it.key.removePrefix("enum:").removeSuffix("'")}" }
        // An update can still declare an enum but no longer use it. Without its initializer
        // the next process cannot restore the entries. Static indices may change freely.
        val linked = enums.map { it.substringAfter(' ') }.sorted()
        val marker = sha((names + linked).joinToString("\n"))
        return (listOf(marker) + enums).joinToString("\n")
    }

    fun write(label: String): ByteArray {
        // interpreted code could not tell the two classes apart
        if (doubled.isNotEmpty() || mixed.isNotEmpty())
            for (p in parts) if (p !== own || universal == null) p.leaveStale()
        val hostId = universal?.family ?: own.installed.hostId
        val entries = parts.flatMap { p -> p.entries.map { p to it } } + looks()
        for ((p, e) in entries) places[e.code] = p to e.where
        for ((_, e) in entries) fn(e.code, entry = true)
        linkBridges()
        universal?.entries(entries.map { (p, e) -> p.at(e.id) to real(e.code) })
        val k = ANY_KEYS.map { keys.getOrPut(it) { keys.size } }
        val o = UpdateWriter()
        fun v(x: Int) = o.v(x)
        fun str(x: String) = o.text(x)
        o.header(hostId, label)
        val ns = fns.map { s(if (debugNames) it.name else "") }
        val cn = classes.map { s(it.name) }
        // apart from the code: a new line in a file moves all functions behind it
        val places = fns.map { f -> f.file.takeIf { hasLines }?.let(::s) to f.firstLine }
        val saved = saved()
        v(strs.size + listOfNotNull(saved).size)
        for (x in strs.keys) str(x)
        saved?.let(::str)
        v(longs.size)
        longs.keys.forEach(o::long)
        v(classes.size)
        for ((i, c) in classes.withIndex()) {
            v(cn[i])
            v(c.sup?.let(::real)?.id ?: -1)
            v(c.ifaces.size)
            for (x in c.ifaces) v(real(x).id)
            v(c.nf)
            v(c.flags)
            v(c.methods.size)
            for ((kk, m) in c.methods) {
                v(keys[kk]!!)
                v(real(m).id)
            }
            val br =
                c.bridge.entries.flatMap { (kk, m) -> members(kk).map { it to real(m).id } }.toMap()
            // an override that native code cannot reach would silently not be called
            for ((m, kk) in c.bridge.entries.groupBy({ it.value }, { it.key })) if (
                kk.any { k -> parts.any { it.installed.isFixed(c.nativeBridge, k) } } ||
                    kk.none { k ->
                        members(k).isNotEmpty() || ANY_MEMBERS.any { k.endsWith(".$it") }
                    } && m !in c.methods.filterKeys { it == "compareTo" }.values
            )
                errors.add(
                    "${c.ir?.let { loc(it) + ": " }.orEmpty()}${c.name} overrides ${m.name}, but the installed app cannot call the new version. Keep the inherited implementation or ship the override in the next store build"
                )
            v(br.size)
            for ((a, b) in br) {
                v(a)
                v(b)
            }
            v(c.cells.size)
            for (x in c.cells) v(x)
        }
        o.functions(ns)
        v(keys.size)
        v(statics.size)
        for (x in statics) v(real(x.init!!).id)
        v(entries.size)
        for ((p, e) in entries) {
            v(p.at(e.id))
            v(real(e.code).id)
        }
        for (x in k) v(x)
        v(parts.sumOf { it.reinit.size })
        var offset = 0
        // A compile-only dependency may be supplied by another linked part. Its values
        // must be ready too, without changing any assigned part numbers.
        val initOrder =
            if (parts.any { it.reload.isNotEmpty() })
                dependencyOrder(parts) { p -> parts.filter { p.installed.knows(it.exports.name) } }
            else parts
        for (p in initOrder) for ((a, b, c) in p.reinit) {
            universal?.native(-1, offset + 1, p.at(b))
            if (c >= 0) universal?.native(-1, offset + 2, p.at(c))
            offset += 3
            v(p.at(a))
            v(p.at(b))
            v(if (c < 0) c else p.at(c))
        }
        v(flags())
        val texts = parts.flatMap { it.texts }
        v(texts.size)
        for (t in texts) o.resource(t.path, t.offset, t.size, t.record)
        val groups = ReloadItem.dirty(parts)
        v(groups.size)
        fun bits(hash: String) = hash.toULong(16).toLong()
        for (x in groups) o.group(
            x.key,
            x.entry,
            bits(x.code),
            bits(x.shape),
            bits(x.installedShape ?: "0"),
            x.calls,
            x.installedCalls,
        )
        val files = parts.flatMap { it.files }
        v(files.size)
        for (x in files) {
            o.fileHeader(x.path, x.name, x.needsDisk, x.content.size)
            if (x.content.isNotEmpty()) universal?.file(o.size(), x.content.size)
            o.write(x.content)
        }
        v(if (hasLines) places.size else 0)
        if (hasLines)
            for ((file, line) in places) {
                v(file ?: -1)
                if (file != null) v(line)
            }
        if (own.installed.uses.isNotEmpty()) {
            v(own.installed.uses.size)
            for ((name, id) in own.installed.uses) {
                str(name)
                str(id)
            }
        }
        val bytes = o.toByteArray()
        return universal?.pack(bytes) ?: bytes
    }

    private fun UpdateWriter.functions(ns: List<Int>) {
        v(fns.size)
        for ((i, f) in fns.withIndex()) {
            val start = size()
            v(ns[i])
            v(f.pk.size)
            for (x in f.pk) v(x)
            v(f.ret)
            v(f.nregs.coerceAtLeast(f.pk.size))
            v((if (f.suspend) 1 else 0) + (if (f.sync) 2 else 0))
            v(f.code.size)
            for (x in f.code) v(x)
            v(f.handlers.size)
            for (h in f.handlers) for (x in h) v(x)
            lines(if (hasLines && f.file != null) f.lines else emptyList())
            universal?.function(i, f, start, size())
        }
    }

    var debugNames = true

    /** Whether the update says where its code comes from. */
    var hasLines = true

    fun dump(): String =
        fns.joinToString("\n") { f ->
            "fn ${f.id} ${f.name} regs=${f.nregs} pk=${f.pk} ret=${f.ret}\n  " +
                f.code.joinToString(" ")
        }
}

/** Safety and the linker can find the same problem. Keep one reason in the set. */
internal fun changedCodeProblem(at: String, why: String) =
    "$at changed or uses something that changed, but cannot be translated: $why"

/**
 * Only suggest an API declaration when we know its owner. A reified call or a particular
 * combination of default arguments may need a call in the store build even with the API enabled.
 */
private fun Gen.libraryEntry(key: String): String? {
    val n = natives[key] ?: return null
    if (n.kind != "call" && n.kind != "new") return null
    if (n.mask != 0L || n.targs.isNotEmpty() || !(n.extra as? Map<*, *>).isNullOrEmpty())
        return null
    val f = n.target as? IrFunction ?: return null
    if (clr || isApp(f) || isOther(f) || f.visibility != DescriptorVisibilities.PUBLIC) return null
    var owner: IrDeclarationWithName =
        (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner ?: f
    while (owner.parent is IrClass) owner = owner.parentAsClass
    val pkg = (owner.parent as? IrPackageFragment)?.packageFqName ?: return null
    val entry = "${pkg.asString()}/${owner.name.asString()}"
    return entry.takeIf { it.matches(Regex("""[a-zA-Z_][\w.]*/[a-zA-Z_]\w*""")) }
}

/** The runtime looks for these four. */
private val ANY_KEYS = listOf("equals(kotlin.Any?)", "hashCode()", "toString()", "compareTo")

/** Every object of a patch class forwards these itself. */
private val ANY_MEMBERS =
    listOf(
        "equals(kotlin.Any?):kotlin.Boolean",
        "hashCode():kotlin.Int",
        "toString():kotlin.String",
    )

/**
 * Content hash of a function, stable across builds: symbols by key, nested functions and local
 * classes by content.
 */
class Hash(val g: Gen, val constKey: (IrFunction) -> String) {
    val text = java.util.TreeMap<String, String>()
    private val memo = HashMap<Any, String>()
    private val open = HashSet<Any>()

    fun of(f: GFn): String {
        memo[f]?.let {
            return it
        }
        f.ext?.let { x ->
            return x.name + g.others.content(x.name)?.content.orEmpty()
        }
        if (!open.add(f)) return "rec:" + f.name
        val sb = StringBuilder()
        sb.append(f.pk).append(f.ret).append(f.suspend)
        if (f.sync) sb.append("sync")
        for ((name, content) in f.copied) sb.append(name).append(content)
        for (type in f.types) sb.append(type)
        f.bad?.let { sb.append("BAD").append(it) }
        var i = 0
        val fx = f.fixes.sortedBy { it.pos }
        var p = 0
        while (p < f.code.size.coerceAtMost(f.n)) {
            val same = f.same[p]
            if (same != null) {
                sb.append(same.second).append(' ')
                p = same.first
                while (i < fx.size && fx[i].pos < p) i++
                continue
            }
            if (i < fx.size && fx[i].pos == p) {
                val x = fx[i++]
                sb.append(x.kind)
                    .append(
                        when (x.kind) {
                            'F' ->
                                if (x.v is Callee) of(x.v)
                                else {
                                    val t = x.v as IrFunction
                                    Keys.fn(t) +
                                        constKey(t) +
                                        if (t.isInline && t.body != null)
                                            of(g.function(t).also { g.drain() })
                                        else ""
                                }
                            'I' -> of(x.v as GFn)
                            'C' -> cls(x.v as GCls)
                            'V' -> (x.v as GStatic).let { it.key + (it.init?.let(::of) ?: "") }
                            else -> x.means ?: x.v.toString()
                        }
                    )
            } else sb.append(f.code[p])
            sb.append(' ')
            p++
        }
        for (h in f.handlers) sb.append(h.toList())
        open.remove(f)
        if (System.getenv("OVERDUB_SYM") != null) text[f.name] = sb.toString()
        val r = sha(sb.toString())
        if (open.isEmpty()) memo[f] = r
        return r
    }

    private fun of(c: Callee): String {
        val f = g.others.content("fn:" + c.key)
        return c.key + f?.sig.orEmpty() + if (c.inline) f?.content.orEmpty() else ""
    }

    fun cls(c: GCls): String {
        memo[c]?.let {
            return it
        }
        if (c.ext != null) return c.name
        if (!open.add(c)) return "rec:" + c.name
        val r =
            sha(
                c.name +
                    c.nf +
                    c.seen +
                    c.flags +
                    c.sup?.let { cls(it) } +
                    c.ifaces.map { cls(it) } +
                    c.methods.map { it.key + of(it.value) } +
                    // native code only finds these members by the names of what they override
                    c.bridge.keys.sorted() +
                    (c.bridgeInNewApp ?: c.nativeBridge) +
                    c.cells.joinToString("") { "V$it" }
            )
        open.remove(c)
        if (open.isEmpty()) memo[c] = r
        return r
    }
}
