package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.parts.Manifest
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs

class ThunkSizeTest {
    @Test
    fun `thunks check required arguments without embedding a cast message for each type`() {
        // The private function never touches ticket, so only the thunk can reject a bad value.
        val app =
            Build(
                """
                class Ticket
                private fun accept(ticket: Ticket, other: Ticket?): String =
                    if (other == null) "one" else "two"
                """
            )
        app.compileHost()
        val natives = Manifest(app.manifestLines()).natives
        val id = natives.entries.single { it.key.startsWith("call:sample/App.kt/accept(") }.value
        Compiler.classLoader(app.host).use { loader ->
            val host = loader.loadClass("sample.Host").getField("INSTANCE").get(null)
            val call = host.javaClass.methods.single { it.name == "call" }
            val ticket = loader.loadClass("sample.Ticket").getConstructor().newInstance()
            fun accept(first: Any?, second: Any?): Any? {
                val args = arrayOf(null, first, second)
                call.invoke(host, id, args, LongArray(3), 1)
                return args[1]
            }
            assertEquals("one", accept(ticket, null))
            assertEquals("two", accept(ticket, ticket))
            assertIs<NullPointerException>(
                assertFailsWith<InvocationTargetException> { accept(null, null) }.cause
            )
            assertIs<ClassCastException>(
                assertFailsWith<InvocationTargetException> { accept("wrong", null) }.cause
            )
        }
        val code = app.host.resolve("sample/AppKt.class").readBytes().toString(Charsets.ISO_8859_1)
        assertFalse("null cannot be cast to non-null type sample.Ticket" in code)
    }
}
