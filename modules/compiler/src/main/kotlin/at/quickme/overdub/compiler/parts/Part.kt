package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.ModuleState
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.host.ResourceCalls
import at.quickme.overdub.compiler.patch.ModuleFiles
import at.quickme.overdub.compiler.patch.PatchFile
import at.quickme.overdub.compiler.patch.PatchText
import at.quickme.overdub.compiler.patch.ReloadItem
import at.quickme.overdub.op.Op
import org.jetbrains.kotlin.ir.declarations.IrFunction

/**
 * The version of a new overridable member for the objects of one class.
 *
 * @param member the member as a reference, see `Gen.virtual`
 * @param cls the class, or null for the one that declares the member and so fits every object
 */
internal class Version(
    val member: String,
    val cls: String?,
    val ofInterface: Boolean,
    val depth: Int,
    val code: GFn,
)

/** The new code for the function or initializer with the number [id] in the installed module. */
internal class Entry(val id: Int, val code: GFn, val where: String)

/**
 * Code that would be wrong as native code next to some updates.
 * - `x::class`: an object that exists only in the update has a class that native code does not
 *   know, so this code has to be in the update if [types] can stand for one.
 * - `this::onEvent`: the update makes objects of its own for references. They are equal to each
 *   other, but not to those of native code. So all code with the same one of [references] is in the
 *   update, or none.
 *
 * @param why why it cannot be translated, null if it can
 */
internal class Look(
    val key: String,
    val id: Int,
    val code: GFn?,
    val why: String?,
    val types: Set<String>,
    val references: Set<String>,
) {
    val canMove
        get() = why == null && code != null && id >= 0

    /** @param supers the names of a class and of all above it */
    fun sees(supers: Set<String>) = types.any { it == ANY || it in supers }

    companion object {
        const val ANY = "kotlin.Any"
    }
}

/** The hash of a class or file in the installed app and in the new version, null without it. */
internal class Content(val old: String?, val now: String?) {
    val isDifferent
        get() = old != now
}

/**
 * What one module of the app contributes to an update. The module that starts the app puts all of
 * them together, see `Link`. Until then every reference to another module is a name.
 */
internal class Part(
    /** Numbers and builds in the installed app. */
    val installed: Manifest,
    val exports: Exports,
) {
    /** What the installed app has of it. */
    val shipped: Exports by lazy { Exports.of(installed.lines) }

    /** What Java code can use besides [exports], see [forJava]. */
    var moreForJava = Exports(exports.name, exports.host)

    /** The full names of its classes, each with the names of itself and of all above it. */
    val above: Map<String, Set<String>>
        get() =
            (exports.classes + moreForJava.classes).entries.associate { (name, c) ->
                name.removeSuffix("'") to c.supers
            }

    /**
     * What the Java code of this module and of others has copied from it or calls in it, if that is
     * not the same any more.
     */
    fun changedForJava(others: List<Part>): String? =
        changedForJava(
            shipped.with(Exports.of(installed.forJava)),
            exports.with(moreForJava),
            others.flatMap { listOf(it.exports, it.moreForJava) },
        )

    /** The entry points that the code of other modules can use, with the names they have there. */
    val offered: Set<String> by lazy {
        installed.natives.keys.filter(::offers).mapTo(HashSet()) { Keys.of(exports.name, it) }
    }

    /**
     * Whether other modules can use the entry point [key]. Not if it reads an image from the
     * installed app, although it could be in the update: a module without the UI of Compose has no
     * way to look there.
     */
    fun offers(key: String) =
        key !in installed.hidden &&
            !("files" !in installed.resources.takes && ResourceCalls.isReader(key))

    /** The place in the list of modules, see `Op.PART`. */
    var number = 0

    val entries = ArrayList<Entry>()

    /** Start values to compute again in a running app: initializer, setter and getter. */
    val reinit = ArrayList<Triple<Int, Int, Int>>()
    var versions: List<Version> = emptyList()
    var looks: List<Look> = emptyList()

    /** The functions and properties that its code in the update has a reference to. */
    var references: Set<String> = emptySet()
    var texts: Collection<PatchText> = emptyList()
    var files: Collection<PatchFile> = emptyList()

    /** What its code does with files, and what others have to know about its own. */
    var resources: ModuleFiles? = null

    /**
     * Static values and objects that a running app can lose, because they always come out the same.
     */
    var stateless: Set<String> = emptySet()
    var reload: List<ReloadItem> = emptyList()

    /**
     * Leaves out the functions that are here only to make a remembered value again. They must not
     * be the reason that an update is refused.
     */
    fun leaveStale() {
        val ids = reload.mapTo(HashSet()) { it.refreshed } - -1
        if (ids.isEmpty()) return
        entries.removeAll { it.id in ids }
        reload = reload.map {
            if (it.refreshed >= 0) ReloadItem(it.names, it.uses, null, it.group) else it
        }
    }

    /** Edits used here from compile-only modules that downstream compilers may not see. */
    var affectedUses: Set<String> = emptySet()

    /** Classes that exist only in the update, with the names of all that is above them. */
    var classes: Map<String, Set<String>> = emptyMap()

    /** Its classes, source files and resources, see [ModuleState]. */
    var content: Map<String, Content> = emptyMap()

    /** It replaces classes of the app, so it can only take over at a start. */
    var replaces = false

    /** Modules of the app without the plugin that use this one. */
    var users: List<String> = emptyList()

    /** The code is compiled against it, but only another module can put it into the app. */
    var isCompileOnly = false

    /**
     * Whether the module is another one than in the installed app. All that it has for the update
     * counts, too: whatever leaves this module out must not lose anything of it.
     */
    val isChanged: Boolean
        get() =
            isBroken ||
                content.values.any { it.isDifferent } ||
                listOf(entries, reinit, versions, texts, files, classes.keys).any {
                    it.isNotEmpty()
                }

    /** For a message: the first few things that are different, by the names in [content]. */
    fun changes(): String {
        val all = content.filterValues { it.isDifferent }.keys
        if (all.isEmpty()) return ""
        return all.take(FEW).joinToString(prefix = " (") + if (all.size > FEW) ", …)" else ")"
    }

    var report = ""

    /** Nobody could compare it with the installed app, so nothing else in here means anything. */
    var isBroken = false

    /** Why the change in this module cannot be an update. */
    var errors: List<String> = emptyList()

    /** Changed functions, which other code of the update calls without the app in between. */
    var isPatched: (String, IrFunction?) -> Boolean = { _, _ -> false }

    /** Functions that the app has, but without a check: only the update has the right version. */
    var isDirect: (String, IrFunction?) -> Boolean = { _, _ -> false }

    /** A function, class or static value that others refer to by name. */
    var names: Map<String, Any> = emptyMap()
    var find: (String) -> Any? = { names[it] }

    fun at(id: Int) = id or (number shl Op.PART)

    private companion object {
        const val FEW = 3
    }
}
