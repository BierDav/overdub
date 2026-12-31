package at.quickme.overdub.compiler

import kotlin.test.Test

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
}
