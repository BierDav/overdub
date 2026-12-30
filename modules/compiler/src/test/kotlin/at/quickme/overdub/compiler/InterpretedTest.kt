package at.quickme.overdub.compiler

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import org.jetbrains.org.objectweb.asm.ClassReader
import org.jetbrains.org.objectweb.asm.ClassVisitor
import org.jetbrains.org.objectweb.asm.MethodVisitor
import org.jetbrains.org.objectweb.asm.Opcodes

/** Runs an app natively and with every function interpreted; both have to give the same result. */
class InterpretedTest {
    @Test
    fun `everything interpreted behaves like native`() {
        val source =
            """
            enum class Level { LOW, HIGH }
            interface Shape { fun area(): Double }
            class Square(val side: Double) : Shape { override fun area() = side * side }
            fun fib(n: Int): Long = if (n < 2) n.toLong() else fib(n - 1) + fib(n - 2)
            fun level(x: Int) = if (x > 10) Level.HIGH else Level.LOW
            fun safe(block: () -> Int): String = try { "ok " + block() } catch (e: IllegalStateException) { "failed " + e.message } finally { }
            fun result(): String {
                val shapes: List<Shape> = listOf(Square(1.5), Square(2.0))
                var shifted = -17
                repeat(3) { shifted = shifted shr 1 }
                return listOf(fib(15), level(11), shapes.sumOf { it.area() }, safe { 1 }, safe { error("no") }, shifted, -17 ushr 28).toString()
            }
            """
        val app = Build(source)
        app.compile(app.host, "mode" to "force", "out" to app.patch.path)
        assertEquals(app.run(app.host, patched = false), app.run(app.host, patched = true))
    }

    @Test
    fun `value of a composable block in an inline lambda`() {
        val app =
            Build(
                composeApp(
                    """
                    @Composable fun App() {
                        val states = listOf("a", "b").associate { page -> key(page) { page to remember { page + "!" } } }
                        Text(states.toString() + Store.count)
                    }
                    """
                )
            )
        app.compile(app.host, "mode" to "force", "out" to app.patch.path)
        assertEquals(app.run(app.host, patched = false), app.run(app.host, patched = true))
    }

    @Test
    fun `interpreted callers keep the lock of synchronized functions`() {
        fun app(annotation: String, mark: String) =
            """
            class Counter {
                var inside = 0; var clash = false
                $annotation fun step(): String { inside++; if (inside > 1) clash = true; Thread.sleep(2); inside--; return "$mark" }
            }
            fun work(c: Counter): String { var last = ""; repeat(10) { last = c.step() }; return last }
            fun result(): String {
                val c = Counter()
                val t = List(4) { kotlin.concurrent.thread { work(c) } }
                t.forEach { it.join() }
                return "" + c.clash + work(c)
            }
            """
        assertPatchMatchesNative(app("@Synchronized", "?"), app("@Synchronized", "!"))
        val force = Build(app("@Synchronized", "!"))
        force.compile(force.host, "mode" to "force", "out" to force.patch.path)
        assertEquals("false!", force.run(force.host, patched = true))
        val removed = Build(app("@Synchronized", "?"))
        removed.compileHost()
        val messages = removed.compilePatch(app("", "!"), expectSuccess = false)
        assertContains(messages, "is no longer @Synchronized")
        assertContains(messages, "Keep @Synchronized")
    }

    @Test
    fun `start values of objects that use the object itself`() {
        fun app(mark: String) =
            """
            val log = ArrayList<String>()
            object Store {
                private val first = load("a")
                val second = { first + load("b") }
                val self: Any = this
                val third by lazy { second() + (self === this) }
                init { log.add("init " + this.first + load("c")) }
                private fun load(name: String): String { log.add("load " + name); return name + "$mark" }
            }
            class Page(val name: String) {
                companion object { val all = listOf(create("x")); val self: Any = this; private fun create(n: String) = Page(n + "$mark") }
            }
            interface Named {
                val name: String
                companion object {
                    val default = named("n")
                    val self: Any = this
                    private fun named(n: String): Named = object : Named { override val name = n + "$mark" }
                }
            }
            fun result(): String =
                Store.third + (Store.self === Store) + Page.all.map { it.name } + (Page.self === Page.Companion) +
                    Named.default.name + (Named.self === Named.Companion) + log
            """
        assertPatchMatchesNative(app("?"), app("!"))
        val force = Build(app("!"))
        force.compile(force.host, "mode" to "force", "out" to force.patch.path)
        assertEquals(force.run(force.host, patched = false), force.run(force.host, patched = true))
    }

    @Test
    fun `entry checks for start values do not read the object that is being created`() {
        // R8 moved such reads in front of the place where the field is set
        val app =
            Build(
                """
                var started = 0
                object Store { val names = ArrayList<String>(); val lock = Any(); init { started++ } }
                fun result(): String = Store.names.toString() + started
                """
            )
        app.compileHost()
        var reads = 0
        var checks = 0
        ClassReader(File(app.host, "sample/Store.class").readBytes())
            .accept(
                object : ClassVisitor(Opcodes.API_VERSION) {
                    override fun visitMethod(
                        access: Int,
                        name: String,
                        descriptor: String,
                        signature: String?,
                        exceptions: Array<out String>?,
                    ): MethodVisitor? {
                        if (name != "<clinit>") return null
                        return object : MethodVisitor(Opcodes.API_VERSION) {
                            override fun visitFieldInsn(
                                opcode: Int,
                                owner: String,
                                name: String,
                                descriptor: String,
                            ) {
                                if (opcode == Opcodes.GETSTATIC && descriptor == "Lsample/Store;")
                                    reads++
                            }

                            override fun visitMethodInsn(
                                opcode: Int,
                                owner: String,
                                name: String,
                                descriptor: String,
                                isInterface: Boolean,
                            ) {
                                if (name == "overdubCall") checks++
                            }
                        }
                    }
                },
                0,
            )
        assertEquals(3, checks)
        assertEquals(0, reads)
    }

    @Test
    fun `read-only Kotlin list in a Java collection type`() {
        val source =
            """
            fun joined(names: Iterable<String>): String = java.lang.String.join("-", names)
            fun result(): String = "[" + joined(emptyList()) + joined(listOf("a", "b")) + java.util.Collections.unmodifiableList(emptyList<String>()) + "]"
            """
        val app = Build(source)
        app.compile(app.host, "mode" to "force", "out" to app.patch.path)
        assertEquals(app.run(app.host, patched = false), app.run(app.host, patched = true))
    }

    @Test
    fun `comparisons of numbers that were nullable`() {
        val source =
            """
            class Page(val total: Int?, val bytes: Long?, val part: Short?, val ratio: Double?)
            fun kind(code: Int?): String = when {
                code == null || code !in 1..0x10FFFF -> "none"
                code <= 0xFFFF -> "small"
                else -> "big"
            }
            fun check(size: Int, p: Page): String {
                var total = p.total
                val r = ArrayList<Boolean>()
                if (total != null && size < total) r += true
                if (p.total != null && p.total > 0 && size >= p.total) r += false
                if (p.bytes != null && size <= p.bytes && p.bytes > size) r += true
                if (p.part != null && p.part < size && size > p.part) r += false
                if (p.ratio != null && p.ratio < 1.5 && size > p.ratio) r += true
                total = total?.plus(1)
                return "" + r + (total != null && total > size) + kind(p.total)
            }
            fun result(): String = listOf(Page(null, null, null, null), Page(3, 9L, 2, 0.5), Page(70000, 1L, 7, 2.5), Page(-1, 4L, 4, 1.0))
                .joinToString { p -> check(2, p) + check(5, p) }
            """
        val app = Build(source)
        app.compile(app.host, "mode" to "force", "out" to app.patch.path)
        assertEquals(app.run(app.host, patched = false), app.run(app.host, patched = true))
    }
}
