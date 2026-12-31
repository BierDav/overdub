@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.*
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.*
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrDeclarationReference
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.visitors.*

/**
 * A complete unlinked part plus this index. The order here is the order of items in a full
 * compilation. Replacing rows in place keeps entry numbers, reload groups and universal slices
 * independent of the order in which the user edited the files.
 */
internal class DevState
private constructor(
    private val sources: Map<String, Source>,
    private val rows: List<Row>,
    private val bodies: Map<Int, String>,
    private val mustBeSame: Map<String, String>,
    private val sensitive: Set<String>,
    private val dependencies: String,
) {
    private class Source(val outline: String, val requires: Set<String>, val always: Boolean)

    private class Row(val file: String, val key: String, val hash: String, val id: Int)

    fun sourcesFor(dirty: Set<String>): Set<String> {
        val files = mutableSetOf<String>()
        fun add(path: String) {
            if (files.add(path)) sources[path]?.requires?.forEach(::add)
        }
        dirty.forEach(::add)
        for ((path, source) in sources) if (source.always) add(path)
        return files
    }

    fun dependenciesMatch(parts: List<Part>) = dependencies == signature(parts, sensitive)

    private fun write(index: File) {
        DataOutputStream(index.outputStream().buffered()).use { o ->
            o.many(sources.entries) { (path, source) ->
                o.text(path)
                o.text(source.outline)
                o.many(source.requires) { o.text(it) }
                o.writeBoolean(source.always)
            }
            o.many(rows) {
                o.text(it.file)
                o.text(it.key)
                o.text(it.hash)
                o.writeInt(it.id)
            }
            o.many(bodies.entries) { (id, hash) ->
                o.writeInt(id)
                o.text(hash)
            }
            o.many(mustBeSame.entries) { (key, hash) ->
                o.text(key)
                o.text(hash)
            }
            o.many(sensitive) { o.text(it) }
            o.text(dependencies)
        }
    }

    fun save(ext: OverdubExtension, part: Part, names: Map<String, Any>, g: Gen): Boolean {
        val cache = File(ext.o.getValue("comparison"))
        val index = File(cache, "index")
        val saved = File(cache, "part")
        val partial = ext.o["subset"] != null
        val old = if (partial) read(index) else null
        val target = if (partial) PartFile.read(saved, part.installed) else part
        part.names = names
        val state = old?.merge(target, part, this) ?: if (partial) return false else this
        // The function around a site can be in a file that this comparison did not see.
        if (partial && missesSite(target, ext.others.parts)) return false
        val patched = state.rows.filter { it.id >= 0 }.associateBy { it.id }
        val keys = target.entries.mapTo(linkedSetOf()) { patched.getValue(it.id).key }
        val direct = target.exports.functions.filterValues { it.sig == Gen.PATCH_ONLY }.keys
        target.report =
            "changed ${keys.size}, new 0, extended classes 0, replaced classes 0, new classes 0, new/changed static properties 0\n" +
                keys.joinToString("") { "  ~ $it\n" }
        PartFile.write(saved, target, target.names, keys, direct, g::codeOf)
        state.write(index)
        if (target.exports.name.isNotEmpty()) {
            // Gradle watches both lines. A new declaration requires a full comparison in
            // callers, while an initializer graph change only needs a dependency check.
            val declarations =
                state.sources.toSortedMap().map { (path, file) -> "$path\t${file.outline}" }
            File(cache, "exports")
                .writeText(Manifest.idOf(declarations) + "\n" + callerInput(target))
        }
        if (!partial) return false
        if (target.exports.name.isEmpty()) {
            if (!state.relink(PartFile.read(saved, part.installed), ext.devOptions)) return false
        } else {
            saved.copyTo(File(ext.o.getValue("out")), overwrite = true)
            File(ext.o.getValue("report")).writeText(target.report)
        }
        File(cache, "merged").writeText("ok")
        return true
    }

    /** No new declarations, no changed effects, no initializer whose value might go stale. */
    private fun merge(all: Part, patch: Part, next: DevState): DevState? {
        for ((path, file) in next.sources) if (
            MISSING in file.requires || sources[path]?.outline != file.outline
        )
            return null
        val old = rows.filter { it.file in next.sources }
        if (old.map { it.key } != next.rows.map { it.key }) return null
        val exports = all.exports.lines().toHashSet()
        if (!patch.exports.lines().all { it in exports }) return null
        val java = all.moreForJava.lines().toHashSet()
        if (!patch.moreForJava.lines().all { it in java }) return null
        val ids = old.mapTo(hashSetOf()) { it.id }
        val updated = next.rows.withIndex().associate { it.value.key to it.index }
        val changed = next.rows.filterIndexed { i, row -> row.hash != old[i].hash }
        if (changed.any { it.id < 0 || Keys.forAll("fn:" + it.key) in sensitive }) return null
        if (
            patch.resources?.uses?.let {
                it.gifts.isNotEmpty() ||
                    it.lost.isNotEmpty() ||
                    it.unknown.isNotEmpty() ||
                    it.addresses.isNotEmpty() ||
                    it.ownReader != null
            } == true || patch.resources?.addressing?.isNotEmpty() == true
        )
            return null
        val entries = (all.entries.filter { it.id !in ids } + patch.entries).associateBy { it.id }
        all.entries.clear()
        rows.mapNotNullTo(all.entries) { entries[it.id] }
        all.reload =
            all.reload.mapIndexed { i, item ->
                val n = rows.getOrNull(i)?.let { updated[it.key] }
                if (n != null) patch.reload[n] else item
            }
        val looks = (all.looks.filter { it.key !in updated } + patch.looks).associateBy { it.key }
        all.looks = rows.mapNotNull { looks[it.key] }
        all.content += patch.content.filterValues { it.now != null }
        all.names =
            all.names.filterKeys { name -> !name.startsWith("fn:") || name.drop(3) !in updated } +
                patch.names
        return DevState(
            sources + next.sources,
            rows.map { row -> updated[row.key]?.let { next.rows[it] } ?: row },
            bodies.filterKeys { it !in ids } + next.bodies,
            mustBeSame.filterKeys { it !in updated } + next.mustBeSame,
            sensitive + next.sensitive,
            dependencies,
        )
    }

    /** Link only serialized code. A new virtual dispatcher needs IR and takes the ordinary path. */
    fun relink(part: Part, options: Options): Boolean {
        val all = options.modules
        if (
            all.any {
                it.versions.isNotEmpty() ||
                    it.errors.isNotEmpty() ||
                    it.isBroken ||
                    it.isCompileOnly
            }
        )
            return false
        if (FileProblems(listOf(part) + all).find().isNotEmpty()) return false
        val errs = linkedSetOf<String>()
        val java = File(options.main.getValue("contents")).useLines { it.any(::isJava) }
        val modules = neighborsOf(part, all, errs, java)
        val clashes = Clashes(listOf(part) + all)
        if (errs.isNotEmpty() || clashes.changes().isNotEmpty()) return false
        val link = Link(null, part, modules)
        link.throughApp = true
        link.debugNames = options.main["names"] != "false"
        // like a full comparison: the code of unchanged files keeps its old lines
        link.hasLines = false
        link.doubled = clashes.installed
        link.mixed = clashes.mixed
        if (part.installed.family != null)
            link.universal = UniversalWriter(part.installed, bodies, emptyList(), mustBeSame)
        val bytes = link.write(options.main["label"] ?: "patch")
        if (link.errors.isNotEmpty()) return false
        File(options.main.getValue("report"))
            .writeText(
                part.report +
                    all.filter { it.isChanged }
                        .joinToString("") { "module ${it.exports.name}: ${it.report}" } +
                    Later.report(listOf(part) + all) +
                    link.dump()
            )
        File(options.main.getValue("out")).writeBytes(bytes)
        return true
    }

    companion object {
        private const val MISSING = "<missing source>"

        fun read(index: File): DevState =
            DataInputStream(index.inputStream().buffered()).use { i ->
                DevState(
                    i.many {
                            i.text() to
                                Source(i.text(), i.many { i.text() }.toSet(), i.readBoolean())
                        }
                        .toMap(),
                    i.many { Row(i.text(), i.text(), i.text(), i.readInt()) },
                    i.many { i.readInt() to i.text() }.toMap(),
                    i.many { i.text() to i.text() }.toMap(),
                    i.many { i.text() }.toSet(),
                    i.text(),
                )
            }

        /**
         * Consumers need the export table and the graph for changed initializers. Only the linker
         * needs the new bytecode and the actual hashes that make a Compose group dirty.
         */
        private fun callerInput(part: Part): String {
            val graph =
                part.reload.map { item ->
                    listOf(item.reason != null, item.keepsForCallers, item.names, item.uses)
                        .joinToString("\t")
                }
            return Manifest.idOf(listOf(signature(listOf(part), emptySet())), graph)
        }

        private fun signature(parts: List<Part>, sensitive: Set<String>): String {
            val affected =
                if (sensitive.isEmpty()) emptyList()
                else ReloadItem.affectedNames(parts).intersect(sensitive).sorted()
            return Manifest.idOf(
                parts.flatMap { p ->
                    listOf(p.installed.hostId, p.isBroken.toString(), p.isCompileOnly.toString()) +
                        p.exports.lines() +
                        p.moreForJava.lines() +
                        p.errors +
                        p.files.map { it.name } +
                        p.texts.map { sha(it.record) } +
                        p.classes.keys +
                        resourceSignature(p)
                },
                affected,
            )
        }

        private fun List<ReloadItem>.unprepared() = flatMap { it.sites }.filter { !it.isPrepared }

        /** What must not change without another look at all sites. */
        private fun behindSites(items: List<ReloadItem>, others: List<Part>): Set<String> {
            val uses = items.unprepared().flatMapTo(HashSet()) { it.uses }
            val byName = ReloadItem.byName(others.flatMap { it.reload } + items)
            for (i in ReloadItem.behind(uses, byName)) uses += i.uses
            // those with a group run again on their own, such as the screens of a NavHost
            uses.removeAll { name -> byName[name]?.all { it.group != null } == true }
            return uses
        }

        /**
         * Whether a full comparison would choose other functions for the sites than [target] has: a
         * change reaches a new one, or a function has to come or go because of what it calls.
         */
        fun missesSite(target: Part, others: List<Part>): Boolean {
            val items = target.reload
            val all = others.flatMap { it.reload } + items
            val callers = ReloadItem.callers(all)
            for (i in items) {
                val isIn = i.refreshed >= 0
                if (i in callers) {
                    if (!isIn && !i.isChanged && !i.isStuck) return true
                } else if (isIn && i.sites.none { it.isPrepared }) return true
            }
            val reached = ReloadItem.reached(all)
            return items.unprepared().any { site -> site.uses.any { it in reached } }
        }

        private fun resourceSignature(part: Part): String {
            val files = part.resources ?: return ""
            val bytes = java.io.ByteArrayOutputStream()
            DataOutputStream(bytes).use { files.write(it) }
            return sha(bytes.toByteArray())
        }

        fun capture(
            ext: OverdubExtension,
            module: IrModuleFragment,
            part: Part,
            items: List<Item>,
            bodies: Map<Int, String>,
            mustBeSame: Map<String, String>,
            safety: Safety,
        ): DevState? {
            val classes = ext.o["subset"]?.let { File(it).canonicalFile }
            val sources =
                module.files.associate { file ->
                    val path = file.fileEntry.name
                    val always =
                        ext.skipFile(file) ||
                            "/generated/overdub/" in path ||
                            path.endsWith("/Res.kt")
                    val outline = ext.devSources.outlines[path] ?: return null
                    path to Source(outline, references(file, classes), always)
                }
            val rows = items.map {
                Row(
                    it.owner.outerFile()!!.fileEntry.name,
                    it.key,
                    it.hash,
                    part.installed.functions[it.key]?.first ?: -1,
                )
            }
            if (rows.distinctBy { it.key }.size != rows.size) return null
            val sensitive = buildSet {
                addAll(behindSites(part.reload, ext.others.parts))
                for (i in items) if (i.reinit()) {
                    val effect = safety.effect(i.e!!)
                    effect.calls.mapTo(this) { Keys.forAll("fn:" + Keys.fn(it)) }
                    addAll(effect.defaultsOfOthers)
                }
            }
            return DevState(
                sources,
                rows,
                bodies,
                mustBeSame,
                sensitive,
                signature(ext.others.parts, sensitive),
            )
        }

        private fun references(file: IrFile, classes: File?): Set<String> = buildSet {
            val checked = hashSetOf<IrDeclaration>()
            fun addSource(owner: IrDeclaration?) {
                if (owner == null || !checked.add(owner)) return
                val source = owner.outerFile()
                if (source == null) {
                    // A newly introduced call may point to a declaration outside the last
                    // source closure. It must not be encoded as a library call.
                    if (classes != null) {
                        val place = origin(owner.outermost())?.place
                        if (place != null && File(place).absoluteFile == classes) add(MISSING)
                    }
                    return
                }
                if (source !== file) add(source.fileEntry.name)
            }
            file.acceptVoid(
                object : IrTypeVisitorVoid() {
                    override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                    override fun visitType(container: IrElement, type: IrType) {
                        addSource(type.classOrNull?.owner)
                    }

                    override fun visitDeclarationReference(expression: IrDeclarationReference) {
                        addSource(expression.symbol.owner as? IrDeclaration)
                        super.visitDeclarationReference(expression)
                    }
                }
            )
        }
    }
}
