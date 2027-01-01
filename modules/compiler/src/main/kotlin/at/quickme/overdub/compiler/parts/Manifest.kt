package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.Annotations
import at.quickme.overdub.compiler.Member
import at.quickme.overdub.compiler.ModuleState
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.host.SLOTS
import at.quickme.overdub.compiler.patch.InstalledResources
import at.quickme.overdub.compiler.patch.InstalledSlots
import at.quickme.overdub.op.ManifestHeader

/**
 * What the store build has written about one module of the app: a line for everything that an
 * update has to know, with tabs between the columns. The first column says what it is.
 */
internal class Manifest(val lines: List<String>) {
    private val header = ManifestHeader(lines)
    val hostId = header.build.orEmpty()

    /** Versions of Kotlin and of the plugin. */
    var toolchain = ""
        private set

    /** Numbers of the entry points, also of those that only this module may use. */
    val natives = HashMap<String, Int>()

    /** The compatibility group and the entries whose implementations may vary across phones. */
    val family = header.family
    val portable = header.portable.mapTo(hashSetOf(), String::toInt)

    /** The class with a group of entry points, if it is the one that holds a file. */
    private val places = HashMap<Int, String>()

    /** Entry points for functions of this module that others cannot see. */
    val hidden = HashSet<String>()

    /** Numbers of the overridable members that native code can call on objects of an update. */
    val members = HashMap<String, Int>()

    /**
     * The class that native code sees for objects of an update, with a member it does not pass on.
     */
    private val fixedMembers = HashSet<Pair<String, String>>()

    fun isFixed(bridge: String?, member: String) =
        bridge != null && bridge to member in fixedMembers

    /** Functions with their number, or -1, and the hash of their content. */
    val functions = HashMap<String, Pair<Int, String>>()
    val shapes = HashMap<String, String>()
    val properties = HashMap<String, String>()
    val resources = InstalledResources()
    val synchronized = HashSet<String>()
    val bases = HashMap<String, String>()
    val overridable = HashMap<String, HashMap<String, Member>>()
    val fields = HashMap<String, String>()
    val delegations = HashMap<String, String>()
    val order = HashMap<String, List<String>>()
    val slots = HashMap<String, InstalledSlots>()

    /** Hashes of what reflection sees, by declaration, see [Annotations]. */
    val annotations = HashMap<String, String>()

    /** Types and modifiers that only reflection sees, by declaration, see [Annotations.seen]. */
    val seen = HashMap<String, Annotations.Seen>()

    /** Hashes of the classes, source files and resources, see [ModuleState]. */
    val content = HashMap<String, String>()

    /** Files of the module besides its Kotlin code, only if it does not start the app. */
    val contents = ArrayList<String>()

    /** Like [Exports] for the other modules, what the Java code of this module can use. */
    val forJava = ArrayList<String>()

    /** The other modules that updates can change, by name, with the ID of their build. */
    val uses = LinkedHashMap<String, String>()

    /** Modules with the plugin that the app cannot reach, because one between them has none. */
    val cutOff = LinkedHashMap<String, String>()

    /** Modules with the plugin that this one is only compiled against. */
    private val compileOnly = HashSet<String>()

    /** Whether the code of this module can have something of the other [module] in it. */
    fun knows(module: String) = module in uses || module in cutOff || module in compileOnly

    init {
        for (line in lines) read(line.split('\t'))
    }

    private fun read(p: List<String>) {
        when (p[0]) {
            "V" -> toolchain = p.drop(1).joinToString("\t")
            "m" -> uses[p[1]] = p[2]
            "Z" -> cutOff[p[1]] = p[2]
            "c" -> compileOnly.add(p[1])
            "N" -> natives[p[2]] = p[1].toInt()
            "n" -> {
                natives[p[2]] = p[1].toInt()
                hidden.add(p[2])
            }
            "B" -> members[p[2]] = p[1].toInt()
            "s" -> fixedMembers.add(p[1] to p[2])
            "F" -> functions[p[3]] = p[1].toInt() to p[2]
            "C" -> shapes[p[2]] = p[1]
            "P" -> properties[p[2]] = p[1]
            "M" -> synchronized.add(p[1])
            "k" -> content[p[2]] = p[1]
            "d" -> places[p[1].toInt()] = p[2]
            "I" -> contents.add(p.drop(1).joinToString("\t"))
            "j" -> forJava.add(p.drop(1).joinToString("\t"))
            else -> readClass(p)
        }
    }

    /** Which class of a file has the entry point [id], see [ModuleState.hashes]. */
    fun placeOf(id: Int): String? = places[id / SLOTS]

    private fun readClass(p: List<String>) {
        when (p[0]) {
            "G" -> bases[p[2]] = p[1]
            "E" -> overridable.getOrPut(p[1]) { HashMap() }[p[3]] = Member(p[2], p.drop(4))
            "J" -> fields[p[2]] = p[1]
            "K" -> delegations[p[2]] = p[1]
            "O" -> order[p[1]] = p[2].split(';').filter { it.isNotEmpty() }
            "b" -> annotations[p[2]] = p[1]
            "g" -> seen[p[3]] = Annotations.Seen.of(p)
            "S" -> slots[p[4]] = installedSlots(p)
            "R" -> resources.accessors[p[2]] = p[1] to p[3]
            "U" -> resources.files[p[2]] = p[1]
            // An older version of Overdub wrote only the letter. Its updates are refused anyway.
            "T" -> p.getOrNull(1)?.let(resources.takes::add)
        }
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

    companion object {
        /**
         * The ID of a build, from all other [lines] of its manifest: two apps that an update could
         * tell apart must not have the same one. No line is left out, so nobody can forget one.
         *
         * @param more what the manifest does not have, but the app does
         */
        fun idOf(lines: List<String>, more: List<String> = emptyList()): String =
            sha((lines + more).joinToString("\n"))
    }
}
