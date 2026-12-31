package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains

/** What Java code and modules without the plugin have copied from a module stays as it was. */
class CompiledCodeTest {
    /** They do not bring the module into the app, but they were compiled against it. */
    @Test
    fun `modules that are only compiled against the one that changes`() {
        fun app(rate: String, limit: Int, end: String) =
            """
            // MODULE: core
            fun rate(x: String = "$rate") = x
            const val LIMIT = $limit
            // PLAIN: design(only core)
            fun design() = rate()
            // MODULE: feature(only core)
            fun feature() = Limits.limit()
            // FILE: sample/Limits.java
            package sample;
            public class Limits { public static int limit() { return CoreKt.LIMIT; } }
            // PLAIN: other
            fun other() = 1
            // MODULE: app(core, design, feature, other)
            fun result() = design() + feature() + other() + "$end"
            """
        val old = app("red", 10, "")
        val rate = refusal(old, app("green", 10, "!"))
        assertContains(rate, "the module 'core' changed the default value sample/rate(")
        assertContains(rate, "and 'design' uses this module without the plugin")
        val limit = refusal(old, app("red", 20, "!"))
        assertContains(limit, "the module 'core' changed sample/<get-LIMIT>()")
        assertContains(limit, "Java code in the module 'feature' would keep")
        assertUpdateMatchesNative(old, app("red", 10, "!"))
    }

    /** The compiled call only names the class below. */
    @Test
    fun `Java code calls something that a class of another module inherits`() {
        fun app(label: String, end: String) =
            """
            // MODULE: core
            open class Base { @JvmOverloads fun label(x: String = "$label") = x }
            // MODULE: branch(api core)
            class Derived : Base()
            // MODULE: twin
            class Derived { fun label() = "twin" }
            // PLAIN: plain(only branch)
            fun fromJava() = Call.get()
            // FILE: sample/Call.java
            package sample;
            public class Call { public static String get() { return new Derived().label(); } }
            // MODULE: app(core, branch, twin, plain)
            fun result() = fromJava() + "$end"
            """
        val old = app("red", "")
        val message = refusal(old, app("green", "!"))
        assertContains(message, "the module 'core' changed the default value sample.Base.label(")
        assertContains(message, "and 'plain' uses this module without the plugin")
        assertUpdateMatchesNative(old, app("red", "!"))
    }

    @Test
    fun `an internal constant that Java code has copied moves to another module`() {
        fun app(a: String, b: String, end: String) =
            """
            // MODULE: a
            fun a() = 0
            // FILE: Values.kt
            $a
            // MODULE: b
            fun b() = 0
            // FILE: Values.kt
            $b
            // MODULE: app(a, b)
            fun result() = Show.value() + "$end"
            // FILE: sample/Show.java
            package sample;
            public class Show { public static String value() { return "" + ValuesKt.COUNT; } }
            """
        val old = app("internal const val COUNT = 1", "", "")
        for (now in listOf("internal", "public")) {
            val message = refusal(old, app("", "$now const val COUNT = 2", "!"))
            assertContains(message, "the module 'a' changed sample/<get-COUNT>()")
        }
    }

    /** The module that starts the app is one of those where something can move to. */
    @Test
    fun `an internal constant moves between a module and the one that starts the app`() {
        fun app(a: String, own: String, end: String) =
            """
            // MODULE: a
            fun a() = 0
            // FILE: Values.kt
            $a
            // MODULE: app(a)
            fun result() = Show.value() + "$end"
            // FILE: Values.kt
            $own
            // FILE: sample/Show.java
            package sample;
            public class Show { public static String value() { return "" + ValuesKt.COUNT; } }
            """
        fun count(n: Int) = "internal const val COUNT = $n"
        val changes =
            listOf(
                app(count(1), "", "") to app("", count(2), "!"),
                app("", count(1), "") to app(count(2), "", "!"),
            )
        changes.parallelStream().forEach { (old, new) ->
            assertContains(refusal(old, new), "sample/<get-COUNT>()")
        }
    }

    /** The code of both functions is the same as before, and so is every compiled call. */
    @Test
    fun `two functions swap their names for Java`() {
        fun app(red: String, blue: String, end: String) =
            """
            // MODULE: core
            @JvmName("$red") fun red() = "red"
            @JvmName("$blue") fun blue() = "blue"
            // PLAIN: plain(only core)
            fun plain() = Call.get()
            // FILE: sample/Call.java
            package sample;
            public class Call { public static String get() { return CoreKt.first(); } }
            // MODULE: app(core, plain)
            fun result() = plain() + "$end"
            """
        val message = refusal(app("first", "second", ""), app("second", "first", "!"))
        assertContains(message, "the module 'core' changed the meaning of the call")
        assertContains(message, "and 'plain' uses this module without the plugin")
    }

    /** For Java it is only a class of the same package. */
    @Test
    fun `Java code uses a private class of a file`() {
        fun app(label: String, end: String) =
            """
            // MODULE: core
            private object Names { const val LABEL = "$label" }
            fun core() = 1
            fun shown() = Call.get()
            // FILE: sample/Call.java
            package sample;
            public class Call { public static String get() { return Names.LABEL; } }
            // MODULE: app(core)
            fun result() = shown() + "$end"
            """
        val message = refusal(app("red", ""), app("green", "!"))
        assertContains(message, "sample.Names.<get-LABEL>():kotlin.String changed")
        assertContains(message, "Java code in the module 'core' would keep")
    }

    /** Kotlin hides these from other modules, but Java does not know that. */
    @Test
    fun `Java code reads something internal of another module`() {
        fun app(count: Int, label: String, end: String) =
            """
            // MODULE: core
            internal const val COUNT = $count
            internal object Names { @JvmStatic @JvmOverloads fun label(x: String = "$label") = x }
            // MODULE: app(core)
            fun result() = Show.all() + "$end"
            // FILE: sample/Show.java
            package sample;
            public class Show {
                public static String all() { return "" + CoreKt.COUNT + Names.label(); }
            }
            """
        val old = app(1, "old", "")
        val changes =
            mapOf(
                "sample/<get-COUNT>()" to app(2, "old", "!"),
                "the default value sample.Names.label(" to app(1, "new", "!"),
            )
        for ((name, new) in changes) {
            val message = refusal(old, new)
            assertContains(message, "the module 'core' changed $name")
            assertContains(message, "Java code in the module that starts the app would keep")
        }
        assertUpdateMatchesNative(old, app(1, "old", "!"))
    }

    /** Kotlin code cannot see it, so nobody can have copied it. */
    @Test
    fun `something internal changes below modules without Java code`() {
        fun app(count: Int, label: String) =
            """
            // MODULE: core
            internal const val COUNT = $count
            internal fun label(x: String = "$label") = x
            fun all() = label() + COUNT
            // PLAIN: mid(core)
            fun mid() = all()
            // MODULE: app(mid, core)
            fun result() = mid()
            """
        assertUpdateMatchesNative(app(1, "old"), app(2, "new"))
    }
}
