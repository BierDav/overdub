@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.ComposeFiles
import at.quickme.overdub.compiler.Res
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.loc
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.index
import at.quickme.overdub.compiler.value
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/** What the manifest says about the resources of the installed app. */
internal class InstalledResources {
    /** The accessors: a hash of their content, and one of their code. */
    val accessors = HashMap<String, Pair<String, String>>()

    /** A hash of every file, by its path in the app. */
    val files = HashMap<String, String>()

    /**
     * `texts` and `files`: what the app can take from an update. `fontFiles`: it reads fonts only
     * from the disk.
     */
    val takes = HashSet<String>()
}

/** Where the accessor finds its files, in the installed app or in the update. */
internal fun Res.paths(): List<String> = items.mapNotNull { it.value("path") as? String }

/** An image, a font or a file from `files/` that an update brings, or takes away. */
internal class PatchFile(
    val path: String,
    val label: String,
    val content: ByteArray,
    val isRemoved: Boolean = false,
    val needsDisk: Boolean = false,
) {
    /** Compose keeps what it has read under its path, so another content needs another one. */
    val name = if (isRemoved) "" else "overdub/${sha(content)}/$path"
}

/**
 * Finds out which resources are new or changed, and lets their accessors read them from the update.
 *
 * @param all the accessors that Compose has generated
 * @param full the update contains every accessor, not only the changed ones
 */
internal class Resources(
    private val m: IrModuleFragment,
    private val all: Map<String, Res>,
    private val installed: InstalledResources,
    private val prepared: ComposeFiles,
    private val ctx: IrPluginContext,
    full: Boolean,
) {
    private val texts = TextFiles(prepared, ctx)

    /** The paths of those that are not as in the installed app. */
    private val different =
        prepared.hashes.filter { (path, hash) -> installed.files[path] != hash }.keys

    /**
     * They stay in the installed app, but `Res.readBytes` must not find them any more. Without the
     * class `Res` nobody can ask for them.
     */
    private val removed =
        if (prepared.root.isEmpty()) emptyList()
        else (installed.files.keys - prepared.hashes.keys).filter { !isText(it) }.sorted()

    /** By their path in the app. */
    private val changed =
        (different
                .filter { !isText(it) }
                .mapNotNull { path ->
                    val label = prepared.label(path)
                    prepared.file(path)?.let {
                        val needsDisk = "fontFiles" in installed.takes && isFont(label)
                        PatchFile(path, label, it.readBytes(), needsDisk = needsDisk)
                    }
                } +
                removed.map { PatchFile(it, prepared.label(it), ByteArray(0), isRemoved = true) })
            .associateBy { it.path }

    /** The accessors that have to be in the update. */
    val carried: List<Res>

    /** Why there can be no update. */
    val problems = ArrayList<String>()

    /** What the update does right, but maybe not as expected. */
    val notes: List<String>
        get() {
            val seen =
                carried
                    .filter { !it.isText && it.p.visibility.isPublicAPI }
                    .filter { Keys.prop(it.p) in installed.accessors }
                    .flatMap { it.paths() }
                    .distinct()
            val names = changed.values.associateBy { it.name }
            fun note(what: String, files: List<PatchFile>) =
                files
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString(
                        prefix = "Res is public, and code outside of this module $what "
                    ) {
                        it.label
                    }
            return listOfNotNull(
                note("still shows the old", seen.mapNotNull { changed[it] }),
                // The accessor leads there, and the installed app has no such file.
                note("fails when it needs the new", seen.mapNotNull { names[it] }),
            )
        }

    val patchTexts: Collection<PatchText>
        get() = texts.texts.values

    val patchFiles: Collection<PatchFile>
        get() = changed.values

    init {
        val (yes, no) =
            all.filter { (k, v) -> isChanged(v, installed.accessors[k], full) }
                .values
                .partition(::carry)
        carried = yes
        no.groupBy { it.path }.forEach { (path, accessors) -> refuse(path, accessors) }
        refuseFiles(no.flatMap { it.paths() }.toSet())
        if (problems.isEmpty() && changed.isNotEmpty())
            problems +=
                ResourceUses(m, prepared, all.values.map { it.p }.toSet())
                    .problems(changed, carried)
    }

    private fun isChanged(r: Res, old: Pair<String, String>?, full: Boolean): Boolean {
        if (if (full) old?.second != r.code else old?.first != r.content) return true
        // Compose can leave out its hash. A text may then only have moved, and nobody can tell.
        return (!r.isText || r.hash == null) && r.paths().any { it in different }
    }

    private fun carry(r: Res): Boolean {
        val isCarried =
            if (r.isText) "texts" in installed.takes && texts.carry(r.items, r.hash)
            else "files" in installed.takes && carryFiles(r)
        if (isCarried) rename(r)
        return isCarried
    }

    private fun carryFiles(r: Res): Boolean {
        val paths = r.paths()
        if (paths.isEmpty() || paths.size < r.items.size) return false
        if (paths.any { it !in prepared.hashes || it in different && it !in changed }) return false
        for ((item, path) in r.items.zip(paths)) {
            // Code that Overdub cannot lead to the update still finds the file of the installed
            // app.
            val file = changed[path]?.takeIf { path !in installed.files } ?: continue
            item.arguments[item.index("path")] =
                IrConstImpl.string(-1, -1, ctx.irBuiltIns.stringType, file.name)
        }
        return true
    }

    /**
     * Compose takes two resources with the same ID for equal, and would go on to show the old one
     * if the update arrives while the app runs.
     */
    private fun rename(r: Res) {
        val version = sha(r.code + r.paths().map { changed[it]?.name ?: it })
        r.p.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitConstructorCall(expression: IrConstructorCall) {
                    val i = expression.index("id")
                    val id = (expression.arguments.getOrNull(i) as? IrConst)?.value
                    if (id is String && expression.type == r.p.getter?.returnType)
                        expression.arguments[i] =
                            IrConstImpl.string(-1, -1, ctx.irBuiltIns.stringType, "$id@$version")
                    super.visitConstructorCall(expression)
                }
            }
        )
    }

    private fun refuse(path: String, accessors: List<Res>) {
        val names =
            accessors.take(NAMES).joinToString { it.p.name.asString() } +
                if (accessors.size > NAMES) " and ${accessors.size - NAMES} more" else ""
        problems +=
            "resource ${if (path.isEmpty()) "" else "file $path "}changed or is new ($names; " +
                "${loc(accessors[0].p)}). This patch cannot carry it, and the installed app would " +
                "read its old file: ${why(accessors[0])}. $WAY_OUT"
    }

    private fun why(r: Res): String =
        when {
            r.items.isEmpty() -> "its accessor is not as Compose generates it"
            (if (r.isText) "texts" else "files") !in installed.takes -> UNKNOWN_COMPOSE
            r.isText -> "the files of Compose do not fit to its accessor"
            else -> IN_SEVERAL
        }

    /** Files that no accessor points to: those in `files/`, and what Overdub does not know. */
    private fun refuseFiles(named: Set<String>) {
        val known = all.values.flatMap { it.paths() }.toSet()
        for (path in different) {
            if (isText(path) || path in named) continue
            val file = changed[path]
            val reason =
                when {
                    "files" !in installed.takes -> UNKNOWN_COMPOSE
                    prepared.root.isEmpty() -> "the class Res is not as Compose generates it"
                    file == null -> IN_SEVERAL
                    prepared.label(path).startsWith("files/") -> continue
                    path in known || file.name in known -> continue
                    else -> "no accessor as Compose generates it reads the file"
                }
            problems +=
                "file ${prepared.label(path)} changed or is new. This patch cannot carry it, and " +
                    "the installed app would read its old file: $reason. $WAY_OUT"
        }
        if ("files" !in installed.takes)
            for (path in removed) problems +=
                "file ${prepared.label(path)} was removed, but the installed app would still read " +
                    "it: $UNKNOWN_COMPOSE. $WAY_OUT"
    }

    /** All texts of a language are in one file, and their accessors know which of them changed. */
    private fun isText(path: String) = prepared.label(path).startsWith("values")

    /** From `font/` or, for example, `font-de/`. */
    private fun isFont(label: String) = label.substringBefore('/').substringBefore('-') == "font"

    internal companion object {
        /** How many accessors a message names. */
        private const val NAMES = 3
        private const val UNKNOWN_COMPOSE =
            "it was built with a version of Compose that Overdub does not know"
        private const val IN_SEVERAL = "it is in several source sets, or in none"
        const val WAY_OUT = "Undo the change, or ship it with the next store build"
    }
}
