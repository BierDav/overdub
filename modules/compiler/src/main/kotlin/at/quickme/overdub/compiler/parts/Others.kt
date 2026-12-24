@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.no
import at.quickme.overdub.compiler.codegen.sha
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*

/**
 * The other modules that updates can change, as far as this one is compiled against them. The
 * compiler shows only the outside of their declarations. What is behind them comes from their
 * [Exports], by name.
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

    /** `package/name` of everything outside of classes: enough to know whom it belongs to. */
    private val topLevel = HashSet<String>()

    /** Declared by more than one of the modules, so nobody can tell which one is meant. */
    private val ambiguous = HashSet<String>()

    init {
        for (e in parts.map { it.exports }) {
            for ((k, c) in e.classes) classes[k.removeSuffix("'")] = c
            for ((k, f) in e.functions) if (functions.put(k, f) != null) ambiguous.add(k)
            defaults.putAll(e.defaults)
            newMembers.addAll(e.newMembers)
            fresher.addAll(e.fresher)
            for (k in e.functions.keys) k.substringBefore('(').let {
                if ('/' in it) topLevel.add(it)
            }
        }
        for (p in parts) for ((k, f) in p.shipped.functions) before[k] = f.content
    }

    val packages: Set<String> by lazy {
        topLevel.mapTo(HashSet()) { it.substringBefore('/') } +
            classes.keys.map { it.substringBeforeLast('.', "") }
    }

    fun asReplaced() = Others(name, parts, allReplaced = true)

    private fun name(c: IrClass) = c.kotlinFqName.asString()

    fun has(d: IrDeclaration): Boolean {
        if (parts.isEmpty()) return false
        var x = d
        while (true) x = x.parent as? IrDeclaration ?: break
        if (x.parent is IrFile) return false
        if (x is IrClass) return name(x) in classes
        val p = (x.parent as? IrPackageFragment)?.packageFqName?.asString() ?: return false
        val name =
            when (x) {
                is IrProperty -> "<get-${x.name}>"
                is IrField ->
                    "<get-${x.correspondingPropertySymbol?.owner?.name ?: return false}>"
                is IrDeclarationWithName -> x.name.asString()
                else -> return false
            }
        return "$p/$name" in topLevel
    }

    fun cls(c: IrClass): OtherClass? = if (parts.isEmpty()) null else classes[name(c)]

    /** Whether the class exists only in the update. */
    fun replaced(c: IrClass): Boolean =
        parts.isNotEmpty() &&
            c.parent !is IrFile &&
            cls(c)?.let { allReplaced || it.replaced } == true

    fun isKnown(key: String) = key in functions

    fun isNewMember(f: IrFunction) = newMembers.isNotEmpty() && Keys.fn(f) in newMembers

    /** Every way to use a function has to be known to be right, so a gap ends the translation. */
    fun function(f: IrFunction): OtherFunction =
        find(f)
            ?: no(
                if (Keys.fn(f) in ambiguous) "two modules of the app have ${Keys.fn(f)}"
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
        private val UNKNOWN = OtherFunction("", "", null, OtherEffect(null, false, emptySet()))
    }
}
