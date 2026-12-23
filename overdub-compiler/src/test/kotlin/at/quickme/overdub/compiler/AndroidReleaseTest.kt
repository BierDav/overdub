package at.quickme.overdub.compiler

import com.android.tools.r8.CompilationMode
import com.android.tools.r8.Diagnostic
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.OutputMode
import com.android.tools.r8.R8
import com.android.tools.r8.R8Command
import com.android.tools.r8.origin.Origin
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * R8 checks more than the JVM does, for example whether a class has the same method twice. That it
 * also keeps what an update needs can only be tested on a device, see docs/testing.md: R8's output
 * for the JVM crashes in this setup, with and without Overdub.
 */
class AndroidReleaseTest {
    @Test
    fun `R8 accepts an app that takes updates`() {
        val app =
            Build(
                composeApp(
                    """
                    interface Source<T> { suspend fun load(): T }
                    interface Texts : Source<List<String>> { override suspend fun load(): List<String> }
                    class Fixed : Texts { override suspend fun load() = listOf("x", "y") }
                    fun interface Click { fun click(n: Int): Boolean }
                    @JvmInline value class Id(val value: String)
                    data class Line(val id: Id, val number: Int = 1)
                    enum class Mode { On, Off { override val label = "off" }; open val label = "on" }
                    object Words { val greeting by lazy { "Hello" } }
                    interface One<in I : Any, out O : Any> { fun parse(from: I): O }
                    interface Many<in I : Any, out O : Any> { fun parse(from: I): Collection<O> }
                    interface Both<T : Any> : One<Int, T>, Many<String, T> {
                        override fun parse(from: String): Collection<T> = emptyList()
                    }
                    abstract class Lines : Both<Line> {
                        override fun parse(from: Int): Line = Line(Id("b"), from)
                    }
                    @Composable fun App() {
                        val texts = remember { runBlocking { Fixed().load() } }
                        val click = Click { it > 1 }
                        Text(Words.greeting + texts + Line(Id("a")) + Mode.Off.label + click.click(2) + object : Lines() {}.parse("c"))
                    }
                    """
                )
            )
        app.compileHost()
        val out = File(app.patch.parentFile, "app.zip")
        // Gradle turns on assertions for tests. In an Android build R8 runs without its own.
        ClassLoader.getSystemClassLoader().setPackageAssertionStatus("com.android.tools.r8", false)
        val libraries = Compiler.LIBRARIES.filter { "compiler-plugin" !in it.name }
        val classes = app.host.walk().filter { it.extension == "class" }
        val complaints = mutableListOf<String>()
        val handler =
            object : DiagnosticsHandler {
                override fun warning(warning: Diagnostic) {
                    complaints += warning.diagnosticMessage
                }

                override fun info(info: Diagnostic) = Unit
            }
        R8.run(
            R8Command.builder(handler)
                .setMode(CompilationMode.RELEASE)
                .addProgramFiles((classes + libraries).map { it.toPath() }.toList())
                .addLibraryFiles(File(System.getProperty("java.home")).toPath())
                .addProguardConfiguration(RULES, Origin.unknown())
                .setMinApiLevel(MIN_API)
                .setOutput(out.toPath(), OutputMode.DexIndexed)
                .build()
        )
        assertTrue(out.length() > 0)
        // A method that is there twice is only a warning, but the app then gets one of the two.
        assertEquals(emptyList(), complaints.filter { "sample." in it || "overdub" in it })
    }

    private companion object {
        const val MIN_API = 26
        val RULES =
            listOf(
                "-keep class sample.AppKt { java.lang.String result(); }",
                // parts of Compose for the desktop that are not on the class path here
                "-dontwarn **",
                "-ignorewarnings",
            )
    }
}
