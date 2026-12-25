package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains

/** On the JVM a file with functions is a class, too, and an app has only one with a name. */
class SameNameTest {
    @Test
    fun `an object has the name of a file in another module`() {
        fun app(word: String, suffix: String = "") =
            """
            // MODULE: a
            object UtilsKt { @JvmStatic fun value() = "class$suffix" }
            // MODULE: b
            // FILE: Utils.kt
            fun value() = "file"
            // MODULE: consumer(b)
            fun shown() = "$word" + value()
            // MODULE: app(a, consumer)
            fun result() = shown()
            """
        val message = "'a' and 'b' both have the class sample.UtilsKt"
        assertContains(refusal(app("old"), app("new")), message)
        assertContains(refusal(app("old"), app("old", "!")), message)
    }

    @Test
    fun `a file has the name of an object in another module`() {
        fun app(word: String) =
            """
            // MODULE: a
            // FILE: Utils.kt
            fun value() = "file"
            // MODULE: b
            object UtilsKt { @JvmStatic fun value() = "class" }
            // MODULE: consumer(b)
            fun shown() = "$word" + UtilsKt.value()
            // MODULE: app(a, consumer)
            fun result() = shown()
            """
        val message = "'a' and 'b' both have the class sample.UtilsKt"
        assertContains(refusal(app("old"), app("new")), message)
    }

    /** Nothing in the update needs one of the two. */
    @Test
    fun `other code changes next to two things with one name`() {
        fun app(word: String) =
            """
            // MODULE: a
            // FILE: Utils.kt
            fun value() = "file"
            // MODULE: b
            object UtilsKt { @JvmStatic fun value() = "class" }
            // MODULE: app(a, b)
            fun result() = "$word"
            """
        assertUpdateMatchesNative(app("old"), app("new"))
    }
}
