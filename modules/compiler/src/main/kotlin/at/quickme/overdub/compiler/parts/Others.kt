@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.no
import at.quickme.overdub.compiler.codegen.sha
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.ClassId
import org.jetbrains.kotlin.name.FqName

/**
 * The other modules that updates can change, as far as this one is compiled against them. The
 * compiler shows only the outside of their declarations. What is behind them comes from their
 * [Exports], by name.
 *
 * Two modules can each have a function with the same name, and so can a module without the plugin.
 * So a name outside of classes contains the module, see [Keys.of]. The [Origin] of a declaration
 * tells which one it is.
 *
 * @param name the name of this module, empty for the one that starts the app
 * @param allReplaced for the store build, which looks for what an update might need one day: as if
 *   an update had replaced all of their classes
 */
internal class Others(
    val name: String,
    val parts: List<Part>,
    private val allReplaced: Boolean = false,
) {
    private val classes = HashMap<String, OtherClass>()
    private val functions = HashMap<String, OtherFunction>()
    private val before = HashMap<String, String>()
    private val defaults = HashMap<String, OtherFunction>()
    private val newMembers = HashSet<String>()

    /** Static properties with another value than in the installed app. */
    val fresher = HashSet<String>()

    /** `package/name` of every function outside of classes. */
    private val topLevel = HashSet<String>()

    /** Members of a class that is in more than one of the modules. */
    private val ambiguous = HashSet<String>()

    /** The modules that this one is compiled against, by the [Origin.place] of their code. */
    private var places: Map<String, Part> = emptyMap()

    /** The module of a declaration, empty if it is not one of the [parts]. */
    private val modules = HashMap<IrDeclaration, String>()
    private val homes = HashMap<IrDeclaration, String>()

    init {
        for (p in parts) {
            val e = p.exports
            for ((k, c) in e.classes) classes[k.removeSuffix("'")] = c
            for ((k, f) in e.functions) Keys.of(e.name, k).let {
                if (functions.put(it, f) != null) ambiguous.add(it)
                if (Keys.moduleOf(it) != null) topLevel.add(k.substringBefore('('))
            }
            for ((k, f) in e.defaults) defaults[Keys.of(e.name, k)] = f
            newMembers.addAll(e.newMembers)
            e.fresher.mapTo(fresher) { Keys.of(e.name, it) }
            for ((k, f) in p.shipped.functions) before[Keys.of(e.name, k)] = f.content
        }
    }

    /** Has to run before anything asks about a declaration. */
    fun locate(context: IrPluginContext) {
        places =
            parts
                .mapNotNull { p ->
                    val place = context.hostOf(p)?.let(::origin)?.place
                    place?.let { it to p }
                }
                .toMap()
    }

    fun asReplaced() = Others(name, parts, allReplaced = true).also { it.places = places }

    private fun name(c: IrClass) = c.kotlinFqName.asString()

    /** The module with [d], [UNCLEAR], or null for a library and for this module. */
    private fun module(d: IrDeclaration): String? {
        if (parts.isEmpty()) return null
        val x = d.outermost()
        val home = x.parent as? IrPackageFragment ?: return null
        if (home is IrFile) return null
        return modules
            .getOrPut(x) { find(x, home.packageFqName.asString()).orEmpty() }
            .ifEmpty { null }
    }

    private fun find(x: IrDeclaration, home: String): String? {
        val place = origin(x)?.place
        val known = places[place]?.exports
        if (x is IrClass) {
            val all = if (place == null) parts.map { it.exports } else listOfNotNull(known)
            return all.firstOrNull { name(x) in it.classes || name(x) + "'" in it.classes }?.name
        }
        if (place != null) return known?.name
        val name =
            when (x) {
                is IrProperty -> "<get-${x.name}>"
                is IrField -> "<get-${x.correspondingPropertySymbol?.owner?.name ?: return null}>"
                is IrDeclarationWithName -> x.name.asString()
                else -> return null
            }
        return UNCLEAR.takeIf { "$home/$name" in topLevel }
    }

    /** What stands behind the package in the name of [d], which is outside of classes. */
    fun home(d: IrDeclaration): String =
        homes.getOrPut(d) { module(d)?.let(Keys::quoted) ?: origin(d)?.name ?: "_" }

    /** The name of the module with [d], empty for a library and for the one that starts the app. */
    fun moduleOf(d: IrDeclaration): String =
        if (d.outermost().parent is IrFile) name else module(d).orEmpty()

    fun has(d: IrDeclaration): Boolean = module(d) != null

    fun cls(c: IrClass): OtherClass? = if (has(c)) classes[name(c)] else null

    /** Whether the class exists only in the update. */
    fun replaced(c: IrClass): Boolean = cls(c)?.let { allReplaced || it.replaced } == true

    fun isKnown(key: String) = key in functions

    fun isNewMember(f: IrFunction) = newMembers.isNotEmpty() && Keys.fn(f) in newMembers

    /** Every way to use a function has to be known to be right, so a gap ends the translation. */
    fun function(f: IrFunction): OtherFunction =
        find(f)
            ?: no(
                if (Keys.fn(f) in ambiguous)
                    "two modules of the app have the class of ${Keys.fn(f)}"
                else if (module(f) == UNCLEAR)
                    "the compiler does not say to which module ${Keys.fn(f)} belongs"
                else "${Keys.fn(f)} of another module of the app is not known, please report this"
            )

    fun find(f: IrFunction): OtherFunction? {
        val key = Keys.fn(f)
        return functions[key]?.takeIf { key !in ambiguous } ?: if (allReplaced) UNKNOWN else null
    }

    /** What the first use of an `object` does. */
    fun obj(c: IrClass): OtherFunction? = functions[OBJECT + name(c)]

    fun default(f: IrFunction, i: Int): OtherFunction? =
        defaults[Keys.fn(f) + "#" + i] ?: if (allReplaced) UNKNOWN else null

    /** Whether code that was compiled with this inline function is still right. */
    fun isUnchanged(f: IrFunction): Boolean {
        val key = Keys.fn(f)
        return before[key] == functions[key]?.content
    }

    /** What [name], a reference to something in another module, does. */
    fun content(name: String): OtherFunction? {
        val key = name.substringAfter(':')
        return when (name.substringBefore(':')) {
            "default" -> defaults[key]
            "susp" -> functions[name]
            else -> functions[key]
        }
    }

    /**
     * For a function that is not known: a hash of all that could be it. If one of them changes, its
     * callers count as changed.
     */
    fun around(f: IrFunction): String {
        val start = Keys.fn(f).substringBefore('(') + "("
        val all = (functions + defaults).filterKeys { it.startsWith(start) }
        return sha(all.map { (k, x) -> k + x.sig + x.content }.sorted().joinToString())
    }

    companion object {
        /** In front of the name of an `object` among the functions: what its first use does. */
        const val OBJECT = "object "

        /**
         * Instead of the name of a module: one of them has it, but the compiler hides which one.
         */
        private const val UNCLEAR = "?"
        private val UNKNOWN = OtherFunction("", "", null, OtherEffect(null, false, emptySet()))
    }
}

/** The object with the entry points of [p], if this module is compiled against it. */
internal fun IrPluginContext.hostOf(p: Part): IrClass? =
    referenceClass(ClassId.topLevel(FqName(p.exports.host)))?.owner
