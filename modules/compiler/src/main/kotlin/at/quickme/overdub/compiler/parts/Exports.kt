package at.quickme.overdub.compiler.parts

/**
 * What an initializer that uses something of another module has to know about it.
 *
 * @param why why the result depends on when it is computed, null if it does not
 * @param acts whether computing it may also change something
 * @param reads the static properties that it reads
 */
internal class OtherEffect(val why: String?, val acts: Boolean, val reads: Set<String>)

/**
 * A function, a constructor or a default argument of another module.
 *
 * @param sig what callers rely on apart from the signature
 * @param content a hash of the code if it ends up in the callers, as with inline functions
 * @param bad why the interpreter cannot run it, null if it can
 */
internal class OtherFunction(
    val sig: String,
    val content: String,
    val bad: String?,
    val effect: OtherEffect,
)

/**
 * @param replaced whether the class exists only in the update
 * @param fields how many fields an object has there, with those of its super classes
 * @param supers all classes and interfaces above it
 */
internal class OtherClass(
    val replaced: Boolean,
    val fields: Int,
    val flags: Int,
    val supers: Set<String>,
)

/**
 * What a module tells the modules that are compiled against it. They see its declarations as the
 * compiler shows them, but neither their code nor what an update makes of them.
 */
internal class Exports(
    /** Name of the module. */
    val name: String,
    /** Full name of the object with its entry points. */
    val host: String,
) {
    val functions = LinkedHashMap<String, OtherFunction>()

    /** Left out arguments, as `<function>#<number of the parameter>`. */
    val defaults = LinkedHashMap<String, OtherFunction>()
    val classes = LinkedHashMap<String, OtherClass>()

    /** What compiled code can call, and the function that it reaches with that. */
    val calls = LinkedHashMap<Call, String>()

    /** Overridable members that the installed classes do not have. */
    val newMembers = HashSet<String>()

    /** Static properties with another value than in the installed app. */
    val fresher = HashSet<String>()

    /** This and [more] together. */
    fun with(more: Exports) =
        Exports(name, host).also {
            for (some in listOf(this, more)) {
                it.functions += some.functions
                it.defaults += some.defaults
                it.classes += some.classes
                it.calls += some.calls
            }
        }

    fun lines(): List<String> = buildList {
        add("@\t$name\t$host")
        for ((k, f) in functions) add("D\t" + columns(f) + "\t$k")
        for ((k, f) in defaults) add("A\t" + columns(f) + "\t$k")
        for ((k, c) in classes) add(
            "L\t${if (c.replaced) 1 else 0}\t${c.fields}\t${c.flags}\t${c.supers.joinToString(";")}\t$k"
        )
        for ((c, k) in calls) add(
            "a\t${c.name}\t${c.parameters.joinToString(";")}\t${c.result}\t$k"
        )
        for (k in newMembers) add("W\t$k")
        for (k in fresher) add("Q\t$k")
    }

    private fun columns(f: OtherFunction): String {
        val e = f.effect
        return listOf(
                f.sig,
                f.content,
                f.bad.orEmpty(),
                if (e.acts) "!" else if (e.why != null) "?" else "",
                e.why.orEmpty(),
                e.reads.joinToString(";"),
            )
            .joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') }
    }

    companion object {
        fun of(lines: List<String>): Exports {
            val head = lines.firstOrNull { it.startsWith("@\t") }?.split('\t')
            val e = Exports(head?.get(1).orEmpty(), head?.get(2).orEmpty())
            for (line in lines) {
                val p = line.split('\t')
                when (p[0]) {
                    "D" -> e.functions[p[7]] = function(p)
                    "A" -> e.defaults[p[7]] = function(p)
                    "L" ->
                        e.classes[p[5]] =
                            OtherClass(p[1] == "1", p[2].toInt(), p[3].toInt(), set(p[4]))
                    "a" -> e.calls[Call(p[1], p[2].split(';').filter { it != "" }, p[3])] = p[4]
                    "W" -> e.newMembers.add(p[1])
                    "Q" -> e.fresher.add(p[1])
                }
            }
            return e
        }

        private fun set(s: String) = s.split(';').filterTo(LinkedHashSet()) { it.isNotEmpty() }

        private fun function(p: List<String>) =
            OtherFunction(
                p[1],
                p[2],
                p[3].ifEmpty { null },
                OtherEffect(p[5].takeIf { p[4].isNotEmpty() }, p[4] == "!", set(p[6])),
            )
    }
}
