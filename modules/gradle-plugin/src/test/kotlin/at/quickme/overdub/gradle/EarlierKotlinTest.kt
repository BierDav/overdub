package at.quickme.overdub.gradle

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** References to functions with Kotlin 2.4.21, which has another way to compile them. */
class EarlierKotlinTest {
    private val app = TestApp()

    @Test
    fun `references that are adapted to their type`() {
        fun code(label: String) =
            """
            import at.quickme.overdub.Overdub
            import at.quickme.overdub.app.OverdubApp
            import java.io.File

            fun saved() = true
            fun text(s: String = "a") = s
            fun all(vararg s: String) = s.size
            val names = HashSet<String>()
            val bus = ArrayList<Any>()
            fun unit(f: () -> Unit): Any = f
            fun suspending(f: suspend () -> Unit): Any = f
            fun string(f: () -> String): Any = f
            fun number(f: (String) -> Int): Any = f
            fun here() = listOf(unit(::saved), suspending(::saved), string(::text), number(::all), "$label")
            fun there() = listOf(unit(::saved), suspending(::saved), string(::text), number(::all), "$label")
            class Many(vararg val s: String)
            fun given(vararg s: String = arrayOf("a")) {}
            fun each(f: (String) -> Unit): Any = f
            fun whole(f: (Array<String>) -> Unit): Any = f
            fun eachLater(f: suspend (String) -> Unit): Any = f
            fun wholeLater(f: suspend (Array<String>) -> Unit): Any = f
            fun interface Handler { fun on() }
            fun make(f: (() -> Unit) -> Handler): Any = f
            fun one() = listOf(each(::Many), eachLater(::given), each(::all), make(::Handler), "$label")
            fun two() = listOf(whole(::Many), wholeLater(::given), whole(::all), make(::Handler), "$label")
            fun start() { bus.add(unit(::saved)); listOf("a").forEach { names.add(it) } }
            fun stop(): String { bus.remove(unit(::saved)); return "$label" }
            val once = Runnable(::saved).also { bus.add(it); bus.clear() }
            fun run() = Runnable(::saved) == once || "$label" == ""
            fun other() {}
            fun save(f: Any = ::other) = bus.add(f)
            fun fill() { Runnable(::save).run() }
            fun empty(): String { bus.remove(::other); return "$label" }
            fun open() { bus.add(::stop); listOf("a").forEach(names::add) }
            fun close(): String { bus.remove(::stop); return "$label" }

            @OptIn(at.quickme.overdub.OverdubInternalApi::class)
            fun main(arguments: Array<String>) {
                arguments.firstOrNull()?.let { Overdub.install(Overdub.parse(File(it).readBytes(), OverdubApp)) }
                println("${'$'}{here() == there()} ${'$'}{here().toSet().size}")
                println(one().zip(two()) { a, b -> a == b })
                start()
                println(stop() + bus.size)
                fill()
                println(empty() + bus.size)
                open()
                println(close() + bus.size + run())
            }
            """
        build()
        app.write("src/desktopMain/kotlin/Main.kt", code("old"))
        app.run("overdubRelease", "classpath")
        // Kotlin 2.4 finds the first two equal, other than Kotlin 2.5
        val same = "[true, true, false, true, true]"
        assertEquals("true 5\n$same\nold0\nold0\nold0false", start())
        app.write("src/desktopMain/kotlin/Main.kt", code("new"))
        val output = app.run("overdubUpdateDesktop", "-Poverdub.mode=patch").output
        // the library can make a reference to `HashSet.add` as well, so `open` has to stay
        assertEquals(
            "true 5\n$same\nnew0\nnew0\nnew1false",
            start("build/overdub/patch/desktop/update.ovd"),
        )
        assertContains(output, "the reference to stop is not equal to the one at Main.kt:")
        assertFalse("the reference to saved" in output, output)
        app.delete()
    }

    /** Only if the update changes that function: one that stays is native code, which is right. */
    @Test
    fun `an update with an array constructor reference is refused`() {
        fun code(text: String, other: String) =
            app.write(
                "src/commonMain/kotlin/App.kt",
                """
                fun text() = "$text" + make(::Array)[0] + chars(::CharArray)[0]
                fun other() = "$other"
                fun make(f: (Int, (Int) -> String) -> Array<String>) = f(1) { "ok" }
                fun chars(f: (Int, (Int) -> Char) -> CharArray) = f(1) { 'k' }
                """,
            )
        build()
        code("old", "old")
        app.run("overdubRelease")
        code("old", "new")
        app.run("overdubUpdateDesktop", "-Poverdub.mode=patch")
        code("new", "old")
        val refused = app.runner("overdubUpdateDesktop", "-Poverdub.mode=patch").buildAndFail()
        assertContains(refused.output, "App.kt:2: /text()")
        assertContains(refused.output, "the reference to the array constructor Array ")
        app.delete()
    }

    private fun start(vararg arguments: String): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val libraries = File(app.dir, "build/classpath.txt").readText()
        val classes = "${app.dir}/build/classes/kotlin/desktop/main${File.pathSeparator}$libraries"
        return app.output(java, "-cp", classes, "MainKt", *arguments)
    }

    private fun build() =
        app.write(
            "build.gradle.kts",
            """
            plugins {
                kotlin("multiplatform") version "2.4.21"
                kotlin("plugin.compose") version "2.4.21"
                id("at.quickme.overdub") version "${app.version}"
            }
            overdub { release = "1.0" }
            kotlin {
                jvm("desktop")
                sourceSets.commonMain.dependencies {
                    implementation("org.jetbrains.compose.runtime:runtime:1.13.0")
                }
            }
            tasks.register("classpath") {
                val file = layout.buildDirectory.file("classpath.txt")
                val files = files(configurations.named("desktopRuntimeClasspath"))
                inputs.files(files)
                outputs.file(file)
                doLast { file.get().asFile.writeText(files.asPath) }
            }
            """,
        )
}
