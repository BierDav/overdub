package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertEquals

/** Notes about what the JVM cannot do with classes that are in an update. */
class NotInUpdateTest {
    /**
     * The header of each program has five lines.
     *
     * @param isOld whether the store build could not save entries of enums yet
     */
    private fun notes(program: String, isOld: Boolean = false): List<String> {
        val (old, new) = versions(program.trimIndent())
        val app = Build(old)
        app.compileHost()
        if (isOld) app.forgetSavedEntries()
        // the report names each of them twice
        val report = app.compilePatch(new).lines().map { it.trim() }.distinct()
        return report
            .filter {
                "note: App.kt" in it &&
                    ("Serializable" in it || "class of Overdub" in it || "ClassCast" in it)
            }
            .map {
                it.substringAfter("note: ")
                    .substringBefore(", and")
                    .substringBefore(". Java")
                    .trim()
            }
    }

    @Test
    fun `Java serialization`() {
        val program =
            """
            enum class Mode { A<<|, B>> }
            class User(val name: String<<|, val age: Int = 7>>) : java.io.Serializable
            class Screen(val modes: List<Mode?>) : java.io.Serializable
            class Other(val name: String) : java.io.Serializable
            class Plain(val name: String<<|, val age: Int = 7>>)
            class Bad(val code: Int<<|, val more: Int = 1>>) : Exception()
            <<|object Added : java.io.Serializable>>
            object Changed : java.io.Serializable { val x: Int; <<init { x = 1 }|val y: Int; init { x = 1; y = 2 }>> }
            object Same : java.io.Serializable
            fun result() = "" + Changed + Same + User("a").name + Screen(listOf(Mode.A)).modes + Other("b").name + Plain("c").name + Bad(1).code
            """
        val all =
            listOf(
                "App.kt:7: User is Serializable",
                "App.kt:8: Screen is Serializable and holds entries of Mode, which the update changes",
                "App.kt:12: Added is Serializable",
                "App.kt:13: Changed is Serializable",
            )
        assertEquals(all - all[1], notes(program))
        assertEquals(all, notes(program, isOld = true))
    }

    @Test
    fun `the Java class of an object`() {
        assertEquals(
            listOf(
                "App.kt:9: for an object of New, which is in the update, javaClass is a class of Overdub",
                "App.kt:10: for an object of New, which is in the update, ::class.java throws a ClassCastException",
                "App.kt:13: for an object of New, which is in the update, javaClass is a class of Overdub",
                "App.kt:14: for an object of New, which is in the update, ::class.java throws a ClassCastException",
            ),
            notes(
                """
                open class Item
                class Lone
                <<|class New : Item()>>
                fun one(x: Item) = x.javaClass.simpleName
                fun two(x: Item) = x::class.java.simpleName
                fun three(x: Lone) = x.javaClass.simpleName + Item::class.java.simpleName
                fun four(x: Any) = x.javaClass.simpleName
                fun <T : Item> five(x: T) = x.javaClass.simpleName
                fun six(x: Item) = x::class.javaObjectType.simpleName
                <<|class Newer : Item()>>
                fun result() = five(Item()) + six(Item()) + one(Item()) + two(Item()) + three(Lone()) + four(1)<<| + (New() is Item) + Newer()>>
                """
            ),
        )
    }
}
