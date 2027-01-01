package at.quickme.overdub.compiler

import java.io.File
import java.io.NotSerializableException
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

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

    /** The released runtime cannot serialize an interpreted enum entry, even within one update. */
    private fun cannotSave(old: String, new: String) {
        val app = Modules(old)
        app.compileHost()
        app.compileUpdate(new)
        val runtime = File(Compiler.released("overdub-runtime-jvm"))
        app.loader(app.host, Compiler.librariesWith(runtime)).use { loader ->
            assertNull(Compiler.install(loader, app.update.readBytes(), "sample.Host"))
            val result = loader.loadClass("sample.AppKt").getMethod("result")
            val failure = assertFailsWith<InvocationTargetException> { result.invoke(null) }
            assertEquals(
                "at.quickme.overdub.IOC",
                assertIs<NotSerializableException>(failure.cause).message,
            )
        }
    }

    @Test
    fun `a new class can use the comparable bridge without serialization`() {
        val (old, new) =
            program(
                """
            <<|class Page(val n: Int) : Named, Comparable<Page> {
                override fun label() = "p" + n
                override fun compareTo(other: Page) = n - other.n
            }>>
            fun result() = <<"a"|Page(1).label()>>
            """
            )
        assertUpdateMatchesNative(old, new)
    }

    @Test
    fun `a declaration alone cannot restore the entries of an earlier update`() {
        fun sources(use: String) =
            versions(
                "// MODULE: app()\n<<|enum class New { X, Y }>>\nfun result() = <<\"a\"|$use>>"
            )
        val (old, first) = sources("New.Y.name")
        val app = Modules(old)
        app.compileHost()
        app.compileUpdate(first)
        val before = app.saved()?.substringBefore('\n')
        app.compileUpdate(sources("\"b\"")[1])
        val after = app.saved()
        if (Compiler.isReleased) {
            assertNull(before)
            assertNull(after)
            return
        }
        requireNotNull(before)
        kotlin.test.assertTrue(after?.substringBefore('\n') != before || " sample.New" in after)
    }

    @Test
    fun `the shipped app can read a saved entry it knows`() {
        val (old, new) =
            program(
                """
            fun result(): String {
                val saved = System.getProperty("saved.state")
                if (saved != null) return (read(java.util.Base64.getDecoder().decode(saved)) === Mode.ONE).toString()
                return java.util.Base64.getEncoder().encodeToString(write(Mode.ONE))
            }
            """
            )
        if (Compiler.isReleased) return cannotSave(old, new)
        val app = Modules(old)
        app.compileHost()
        app.compileUpdate(new)
        val saved = app.run(app.host, app.update)
        try {
            System.setProperty("saved.state", saved)
            assertEquals("true", app.run(app.host))
        } finally {
            System.clearProperty("saved.state")
        }
    }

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
        if (Compiler.isReleased) return cannotSave(old, new)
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
        if (Compiler.isReleased) return cannotSave(old, new)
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
        if (Compiler.isReleased) return cannotSave(old, new)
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
        if (Compiler.isReleased) {
            val reason = app.compileUpdate(new, expectSuccess = false)
            assertContains(reason, "App.kt:18:")
            assertContains(
                reason,
                "native API not in this app build: bridge:|java.io.Serializable|kotlin.Comparable|sample.Named",
            )
            return
        }
        assertContains(app.compileUpdate(new), "Page is Serializable")
        val result = app.run(app.host, app.update)
        assertContains(result, "java.io.NotSerializableException: sample.Page")
    }

    /** What one update has saved, another one can read only if it has the same name for it. */
    @Test
    fun `an update says whether its classes can be in the saved state`() {
        fun saved(change: String): String? {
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
            return app.saved()?.substringBefore('\n')
        }
        assertEquals(null, saved("class Plain(val a: Int<<|, val b: Int = 1>>)"))
        val updates =
            listOf(
                "class Kept(val a: Int<<|, val b: Int = 1>>) : java.io.Serializable",
                "<<|enum class New { A }>>\nfun last() = <<Mode.TWO.name|New.A.name>>",
                "enum class Size { S<<|, M>> }",
                "enum class Size { S<<|, M, L>> }",
            )
        val markers = updates.map { saved(it) }
        if (Compiler.isReleased) markers.forEach { assertNull(it) }
        else assertEquals(updates.size, markers.filterNotNull().toSet().size)
        // the next update, which still has the new entry
        assertEquals(
            saved("enum class Size { S<<|, M>> }"),
            saved("enum class Size { S<<|, M>> }; fun more() = <<1|2>>; <<|class Added>>"),
        )
    }

    /** The app saves an entry with one update, and the next one reads it. */
    @Test
    fun `an entry that another update has saved`() {
        fun program(n: Int) =
            "// MODULE: app()\n$enums\n" +
                """
                <<|enum class More { X }>>
                val before = arrayOf(Mode.TWO<<|, Mode.ONE, Mode.THREE, Mode.ONE>>)
                fun result(): String {
                    if (<<0|1>> == 1) before.reverse()
                    val saved = System.getProperty("saved.state") ?: return java.util.Base64.getEncoder().encodeToString(write(Mode.entries.last()))
                    return "$n" + (read(java.util.Base64.getDecoder().decode(saved)) === Mode.entries.last())
                }
                """
                    .trimIndent()
        val (old, first) = versions(program(1))
        if (Compiler.isReleased) return cannotSave(old, first)
        val app = Modules(old)
        app.compileHost()
        app.compileUpdate(first)
        val saved = app.run(app.host, app.update)
        app.compileUpdate(
            versions(program(2).replace("enum class More { X }", "fun more() = Mode.ONE"))[1]
        )
        try {
            System.setProperty("saved.state", saved)
            assertEquals("2true", app.run(app.host, app.update))
        } finally {
            System.clearProperty("saved.state")
        }
    }
}
