package at.quickme.overdub.compiler

import at.quickme.overdub.op.Op
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Android saves the state of an app with the serialization of Java. */
class SavedEntriesTest {
    private val enums =
        """
        import java.io.*
        interface Named { fun label(): String }
        enum class Mode { ONE, TWO<<|, THREE { override fun text() = "3" }>>; open fun text() = name.lowercase() }
        enum class Size(val cm: Int) : Named { S(1), M(2)<<|, L(3)>>; override fun label() = name + "=" + cm }
        fun write(x: Any): ByteArray {
            val bytes = ByteArrayOutputStream()
            ObjectOutputStream(bytes).use { it.writeObject(x) }
            return bytes.toByteArray()
        }
        fun read(bytes: ByteArray): Any = ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() }
        """
            .trimIndent()

    private fun program(code: String) = versions("// MODULE: app()\n$enums\n" + code.trimIndent())

    @Test
    fun `entries of an enum`() {
        val (old, new) =
            program(
                """
                enum class Same { A, B }
                class Form(val modes: List<Mode?>, val sizes: List<Size>, val same: Same) : Serializable
                val favorites = arrayOf(Mode.ONE)
                fun result(): String {
                    val all = ArrayList<Any>()
                    all.addAll(Mode.entries)
                    all.addAll(Size.entries)
                    all.addAll(Same.entries)
                    val form = read(write(Form(listOf(Mode.TWO, null), listOf(Size.M), Same.B))) as Form
                    return all.map { read(write(it)) === it }.toString() + form.modes.map { it?.text() } + form.sizes[0].label() + form.same +
                        (read(write(all)) as List<*>) + (form.modes[0] == Mode.TWO) + favorites[0]
                }
                """
            )
        assertUpdateMatchesNative(old, new)
    }

    /** As in an app that Android has started again: nothing has used the enums yet. */
    @Test
    fun `entries that another process has saved`() {
        val (old, new) =
            program(
                """
                fun again(bytes: ByteArray): String {
                    val (mode, size) = read(bytes) as List<*>
                    return "" + (mode === Mode.entries.last()) + (size as Size).label()
                }
                fun result(): String {
                    val coder = java.util.Base64.getDecoder() to java.util.Base64.getEncoder()
                    val saved = System.getProperty("saved.state") ?: return coder.second.encodeToString(write(arrayListOf<Any>(Mode.entries.last(), Size.entries.last())))
                    return again(coder.first.decode(saved))
                }
                """
            )
        val app = Modules(old)
        app.compileHost()
        app.compileUpdate(new)
        val saved = app.run(app.host, app.update)
        try {
            System.setProperty("saved.state", saved)
            assertEquals("trueL=3", app.run(app.host, app.update))
        } finally {
            System.clearProperty("saved.state")
        }
    }

    @Test
    fun `entries of an enum in another module`() {
        val (old, new) =
            versions(
                """
                // MODULE: core()
                interface Named { fun label(): String }
                enum class Mode { ONE, TWO<<|, THREE>> }
                enum class Size : Named { S, M<<|, L>>; override fun label() = name.lowercase() }
                // MODULE: app(core)
                import java.io.*
                fun again(x: Any): Any {
                    val bytes = ByteArrayOutputStream()
                    ObjectOutputStream(bytes).use { it.writeObject(x) }
                    return ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).use { it.readObject() }
                }
                fun result() = Mode.entries.map { again(it) === it }.toString() + (again(Size.entries.last()) as Named).label()
                """
                    .trimIndent()
            )
        assertUpdateMatchesNative(old, new)
    }

    @Test
    fun `an object with the same interfaces as an enum`() {
        val (old, new) =
            program(
                """
                <<|class Page(val n: Int) : Named, Comparable<Page>, Serializable { override fun label() = "p" + n; override fun compareTo(other: Page) = n - other.n }>>
                fun save(x: Any) = runCatching { write(x) }.exceptionOrNull()?.toString()
                fun result(): String = <<"" + save(Size.S)|"" + save(Page(1))>>
                """
            )
        val app = Modules(old)
        app.compileHost()
        assertContains(app.compileUpdate(new), "Page is Serializable")
        val result = app.run(app.host, app.update)
        assertContains(result, "java.io.NotSerializableException: sample.Page")
    }

    /** What Android has saved is lost after such an update, so not after any other. */
    @Test
    fun `an update says whether its classes can be in the saved state`() {
        fun saves(change: String): Boolean {
            val (old, new) =
                versions(
                    """
                    // MODULE: app()
                    interface Named { fun label(): String }
                    enum class Mode { ONE, TWO }
                    $change
                    fun result() = <<"a"|"b">>
                    """
                        .trimIndent()
                )
            val app = Modules(old)
            app.compileHost()
            app.compileUpdate(new)
            return app.flags() and Op.SAVES != 0
        }
        assertFalse(saves("class Plain(val a: Int<<|, val b: Int = 1>>)"))
        assertTrue(saves("class Kept(val a: Int<<|, val b: Int = 1>>) : java.io.Serializable"))
        assertTrue(saves("<<|enum class New { A }>>\nfun last() = <<Mode.TWO.name|New.A.name>>"))
        assertTrue(saves("enum class Size { S<<|, M>> }"))
    }
}
