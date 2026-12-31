package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** The plugin of kotlinx.serialization copies the start of a class into a constructor it adds. */
class SerializationTest {
    private fun app(limit: Int) =
        """
        import kotlinx.serialization.Serializable

        @Serializable
        class Size(val width: Int, val name: String = "w" + width) {
            val double = width * 2
            init { require(width > $limit) { "at least " + $limit } }
        }
        fun size(width: Int) = runCatching { Size(width).run { name + double } }.toString()
        fun result() = size(1) + size(9) + Size.serializer().descriptor
        """

    @Test
    fun `an init block of a serializable class`() {
        assertPatchMatchesNative(app(0), app(5))
    }

    /** Its serializer is in the library, which only takes entries of `java.lang.Enum`. */
    @Test
    fun `an enum with a new entry`() {
        fun app(entries: String, price: Int) =
            """
            import kotlinx.serialization.Serializable
            @Serializable enum class Mode { $entries }
            @Serializable class Settings(val mode: Mode)
            fun result() = "" + Settings.serializer().descriptor.getElementDescriptor(0).elementsCount + $price
            """
        val app = Build(app("A, B", 1))
        app.compileHost()
        assertContains(
            app.compilePatch(app("A, B, C", 1), expectSuccess = false),
            "its serializer needs a real enum, and Mode exists only in the update or is replaced by it",
        )
        app.compilePatch(app("A, B", 2))
        assertEquals("22", app.run(app.host, patched = true))
    }
}
