package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/**
 * Code of the installed app that an update does not bring itself, such as an argument of `super(…)`
 * or an entry of an enum. The update finds out that it changed from what the store build has
 * written about it, so an app that an older version has built does not have this.
 */
class NativeCodeTest {
    @Test
    fun `an override leaves out a changed default value of another module`() {
        val a =
            """
            // MODULE: core
            open class Price(val cents: Int)
            class Tax(net: Int) : Price(net * 2)
            interface Policy { fun tax(tax: Tax = Tax(5), more: Int = 10): Int }
            // MODULE: ui(api core)
            object Local : Policy { override fun tax(tax: Tax, more: Int) = tax.cents + more }
            enum class Kind(val n: Int) { A(Local.tax()), B(Local.tax(Tax(1))) }
            class Row(val n: Int) : Price(Local.tax()) { constructor() : this(Local.tax()) }
            // MODULE: app(ui)
            val start = Local.tax()
            fun result() = "${'$'}{Kind.A.n} ${'$'}{Kind.B.n} ${'$'}{Row().n} ${'$'}{Row(1).cents} ${'$'}start"
            """
        assertUpdateMatchesNative(a, a.replace("net * 2", "net * 3"))
        assertUpdateMatchesNative(a, a.replace("more: Int = 10", "more: Int = 20"))
    }

    @Test
    fun `two values of another module change places`() {
        fun version(low: Int, high: Int) =
            """
            // MODULE: core
            val plainLow = $low
            val plainHigh = $high
            const val LOW = $low
            const val HIGH = $high
            inline fun low() = $low
            inline fun high() = $high
            interface Limits { fun low(n: Int = $low): Int; fun high(n: Int = $high): Int }
            open class Base(val n: Int)
            // MODULE: app(core)
            object Local : Limits { override fun low(n: Int) = n; override fun high(n: Int) = n }
            enum class Kind(val n: Int) {
                A(Local.low() * 10 + Local.high()), B(plainLow * 10 + plainHigh),
                C(LOW * 10 + HIGH), D(low() * 10 + high()),
            }
            class Row : Base(Local.low() * 10 + Local.high())
            class Plain : Base(plainLow * 10 + plainHigh)
            fun result() = Kind.entries.map { it.n }.toString() + Row().n + Plain().n
            """
        assertUpdateMatchesNative(version(1, 2), version(2, 1))
    }

    @Test
    fun `two values of the same module change places`() {
        fun version(low: Int, high: Int) =
            """
            // MODULE: app
            val low = $low
            val high = $high
            object Limits { val low = $low; val high = $high }
            open class Base(val n: Int)
            class Row : Base(low * 10 + high)
            class Page(val n: Int) { constructor() : this(Limits.low * 10 + Limits.high) }
            enum class Kind(val n: Int) { A(low * 10 + high), B(Limits.low * 10 + Limits.high) }
            object One : Base(low * 10 + high)
            fun result() = listOf(Row().n, Page().n, Kind.A.n, Kind.B.n, One.n, low).toString()
            """
        assertUpdateMatchesNative(version(1, 2), version(2, 1))
    }

    @Test
    fun `a text that looks like a note of Compose`() {
        fun version(text: String) =
            """
            // MODULE: app
            open class Base(val n: Int)
            class Row : Base("FunctionKeyMeta($text".length)
            enum class Kind(val n: Int) { A("FunctionKeyMeta($text".length) }
            fun result() = listOf(Row().n, Kind.A.n).toString()
            """
        assertUpdateMatchesNative(version("a"), version("bb"))
    }

    @Test
    fun `two parameters of a constructor change places`() {
        fun version(parameters: String) =
            """
            // MODULE: app
            open class Base(val n: Int)
            class Row($parameters) : Base(low)
            class Page(val n: Int) { constructor($parameters) : this(low * 10 + high) }
            class Body { var n = 0; constructor($parameters) { n = low * 10 + high } }
            open class Later(val get: () -> Int)
            class Lambda($parameters) : Later({ low })
            class Problem($parameters) : Exception("low ${'$'}low")
            class Outer(val n: Int) { inner class Inner($parameters) : Base(low + n) }
            enum class Kind(val row: Row) { A(Row(1, 2)) }
            fun result() =
                listOf(
                    Row(1, 2).n, Page(1, 2).n, Body(1, 2).n, Lambda(1, 2).get(),
                    Problem(1, 2).message, Outer(10).Inner(1, 2).n, Kind.A.row.n,
                ).toString()
            """
        assertUpdateMatchesNative(version("low: Int, high: Int"), version("high: Int, low: Int"))
    }

    @Test
    fun `an annotation moves from a property to its field`() {
        fun version(target: String) =
            """
            // MODULE: app
            @Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD) annotation class Label
            class Model { @$target:Label val title = "a" }
            fun result() = "" + Model::class.java.getDeclaredField("title").annotations.size
            """
        assertContains(refusal(version("property"), version("field")), "title is new or changed")
    }

    @Test
    fun `each type of array has a class and a check of its own`() {
        fun version(word: String, more: String = "") =
            """
            // MODULE: app
            class A
            class B
            fun name(c: Class<*>) = c.name
            fun classes() = "$word" + name(Array<A>::class.java) + name(Array<B>::class.java)
            fun sizes(x: Any) =
                "$word" + (x as? Array<A>)?.size + (x as? Array<String>)?.size + (x as? Array<*>)?.size
            fun result() = classes() + sizes(arrayOf(A())) + sizes(arrayOf("a")) + sizes(1)$more
            """
        assertUpdateMatchesNative(version("old"), version("new"))
        assertContains(
            refusal(version("old"), version("old", " + (A() as? Array<B>)?.size")),
            "the installed app has no check for kotlin.Array<sample.B>. Use an Array<*> and check its elements",
        )
    }

    @Test
    fun `libraries that read annotations would see the old type`() {
        fun version(type: String, more: String = "") =
            """
            // MODULE: app
            annotation class Get(val path: String)
            class Song
            class Album
            interface Api { @Get("all") fun all(): List<$type>; fun plain(): List<$type> }
            class Model { @Get("items") val items: List<$type> = emptyList() }
            fun result() = Api::class.java.getMethod("all").genericReturnType.toString()$more
            """
        val problem = refusal(version("Song"), version("Album"))
        assertContains(problem, "all had the type kotlin.collections.List< sample.Song>")
        assertContains(problem, "items had the type kotlin.collections.List< sample.Song>")
        assertFalse("plain had" in problem)
        // a wildcard is part of the type for Java
        assertContains(refusal(version("Song"), version("out Song")), "all had the type")
        assertUpdateMatchesNative(version("Song"), version("Song", " + 1"))
    }

    @Test
    fun `serialization would go by the old Transient`() {
        fun version(annotation: String) =
            """
            // MODULE: app
            class Model : java.io.Serializable { $annotation val n = 1 }
            fun result() = java.io.ObjectStreamClass.lookup(Model::class.java).fields.size.toString()
            """
        assertContains(refusal(version(""), version("@Transient")), "n got or lost @Transient")
        assertContains(refusal(version("@Transient"), version("")), "n got or lost @Transient")
    }

    @Test
    fun `annotations of one class have an order`() {
        fun version(annotations: String, more: String = "") =
            """
            // MODULE: app
            @Repeatable annotation class Step(val name: String)
            annotation class Other
            $annotations class Model
            fun result() = Model::class.java.getAnnotationsByType(Step::class.java).joinToString()$more
            """
        val a = version("@Other @Step(\"a\") @Step(\"b\")")
        assertContains(refusal(a, version("@Other @Step(\"b\") @Step(\"a\")")), "Model is new or")
        assertUpdateMatchesNative(a, version("@Step(\"a\") @Step(\"b\") @Other", " + 1"))
    }

    @Test
    fun `an array of in String can hold anything`() {
        fun version(word: String, type: String) =
            """
            // MODULE: app
            fun result(): String {
                val x: Any = arrayOf<Any>("x")
                return "$word" + (x as? Array<$type>)?.size + (x as? Array<in String>)?.size
            }
            """
        assertUpdateMatchesNative(version("old", "String"), version("new", "String"))
        assertUpdateMatchesNative(version("old", "String"), version("new", "in String"))
    }

    /** Like `TypeToken` of Gson and `TypeReference` of Jackson. */
    private fun tokens(
        type: String = "Song",
        word: String = "",
        other: String = "",
        more: String = "",
    ) =
        """
        // PLAIN: library
        abstract class Token<T> {
            val type =
                (javaClass.genericSuperclass as java.lang.reflect.ParameterizedType)
                    .actualTypeArguments[0].toString()
        }
        abstract class Box<T> { abstract fun get(): T }
        // MODULE: core(api library)
        class Song
        class Album
        inline fun <reified T> typeOf() = object : Token<T>() {}.type
        // MODULE: app(core)
        fun own() = "$word" + object : Token<List<$type>>() {}.type
        fun inlined() = typeOf<List<$type>>()
        val kept = object : Token<$type>() {}
        fun box() = object : Box<Int>() { override fun get() = 1$more }.get()
        fun result() = own() + inlined() + kept.type + box() + "$other"
        """

    @Test
    fun `an update cannot change the type in a type token`() {
        val problem = refusal(tokens(), tokens(type = "Album"))
        assertEquals(2, problem.split("Token looks for the type in its <…>").size - 1, problem)
        assertContains(
            problem,
            "call:sample/'core'/typeOf():kotlin.String<kotlin.collections.List<",
        )
    }

    @Test
    fun `an object of an update has no type for a type token`() {
        assertContains(refusal(tokens(), tokens(word = "a")), "Token looks for the type in its <…>")
    }

    @Test
    fun `code with a type token goes on next to an update`() {
        assertUpdateMatchesNative(tokens(), tokens(other = "new", more = " + 1"))
    }

    @Test
    fun `the report says what reflection still sees`() {
        fun version(type: String, annotation: String) =
            """
            // MODULE: app
            data class Model(val items: List<$type>) { $annotation val n = 1 }
            fun result() = "$type" + Model(emptyList()).n
            """
        val report = assertUpdateMatchesNative(version("String", ""), version("Int", "@JvmField"))
        assertContains(report, "items had the type kotlin.collections.List< kotlin.String>")
        assertContains(report, "n got or lost @JvmField")
    }

    @Test
    fun `reflection looks at a class inside of a function`() {
        fun version(annotation: String, field: String, type: String) =
            """
            // MODULE: app
            annotation class Label(val name: String)
            fun label(x: Any) = x.javaClass.getAnnotation(Label::class.java).name
            fun isTransient(x: Any) =
                java.lang.reflect.Modifier.isTransient(x.javaClass.getDeclaredField("n").modifiers)
            fun labelled(): Any { @Label("$annotation") class Item; return Item() }
            fun other(): Any { class Item { $field val n = 1 }; return Item() }
            fun generic(): Any { class Item { fun all(): List<$type> = emptyList() }; return Item() }
            fun result() = label(labelled()) + isTransient(other()) +
                generic().javaClass.getMethod("all").genericReturnType
            """
        val a = version("a", "", "String")
        assertContains(refusal(a, version("b", "", "String")), "Item has annotations")
        // an object of the update has no such field and method at all, as the README says
        for (b in listOf(version("a", "@Transient", "String"), version("a", "", "Int"))) {
            val app = Modules(a)
            app.compileHost()
            assertContains(app.compileUpdate(b), "changed 1,")
        }
    }

    @Test
    fun `the store build writes down what nothing compares yet`() {
        fun manifest(box: String, parameter: String): String {
            val app =
                Modules(
                    """
                    // MODULE: app
                    class Box<$box T>
                    class Foo { fun take($parameter) {} }
                    fun result() = ""
                    """
                )
            app.compileHost()
            return app.manifests().toString()
        }
        val a = manifest("", "x: IntArray")
        assertNotEquals(a, manifest("out", "x: IntArray"))
        assertNotEquals(a, manifest("", "vararg x: Int"))
        assertEquals(a, manifest("", "x: IntArray"))
    }

    @Test
    fun `a superclass that asks for the superclass of another class`() {
        // also through a variable, and next to another use of the own class
        val members =
            """
            fun tag() = javaClass.simpleName + this::class.java.name + javaClass
            fun other() = "" + String::class.java.genericSuperclass
            fun direct(x: T) = "" + x.javaClass.genericSuperclass
            fun variable(x: T): String { val c = x.javaClass; return "" + c.genericSuperclass }
            fun let(x: T) = x.javaClass.let { "" + it.genericSuperclass }
            fun parameter(c: Class<*>) = "" + c.genericSuperclass
            """
        fun version(word: String) =
            """
            // PLAIN: library
            open class Far<T : Any> { $members }
            // MODULE: app(library)
            open class Base<T : Any> { $members }
            fun result() =
                object : Base<String>() {}.variable("") + object : Far<String>() {}.let("") + "$word"
            """
        assertUpdateMatchesNative(version("a"), version("b"))
    }

    @Test
    fun `an empty array of arrays`() {
        fun version(type: String, word: String = "") =
            """
            // MODULE: app
            fun empty(): Any = emptyArray<Array<$type>>()
            fun none(): Any = arrayOf<Array<$type>>()
            fun same() = "$word" + emptyArray<Array<Int>>().javaClass.name
            fun result() = empty().javaClass.name + none().javaClass.name + same()
            """
        assertUpdateMatchesNative(version("Int"), version("Int", "new"))
        assertContains(
            refusal(version("Int"), version("String")),
            "emptyArray():kotlin.Array<kotlin.Array<kotlin.String>>",
        )
    }

    @Test
    fun `a superclass finds its own superclass in other ways`() {
        fun version(ask: String, more: String = "") =
            """
            // PLAIN: library
            open class Far<T> {
                val type by lazy { ${ask.replace("NAME", "Far")}.toString() }
                private fun above(c: Class<*>) = c.genericSuperclass
            }
            // MODULE: app(library)
            open class Base<T> {
                val type by lazy { ${ask.replace("NAME", "Base")}.toString() }
                private fun above(c: Class<*>) = c.genericSuperclass
            }
            fun far() = object : Far<String>() {}.type$more
            fun near() = object : Base<String>() {}.type$more
            fun result() = far() + near()
            """
        for (ask in
            listOf(
                "javaClass.genericSuperclass",
                "this::class.java.genericSuperclass",
                "javaClass.let { it.genericSuperclass }",
                "above(javaClass)",
                "run { val c = this@NAME.javaClass; c.genericSuperclass }",
            )) {
            val problem = refusal(version(ask), version(ask, " + 1"))
            assertContains(problem, "Far looks for the type", message = ask)
            assertContains(problem, "Base looks for the type", message = ask)
        }
    }

    @Test
    fun `annotations of accessors in a function and of a file`() {
        fun version(getter: String, file: String) =
            """
            // MODULE: app
            @Target(AnnotationTarget.FILE, AnnotationTarget.PROPERTY_GETTER)
            annotation class Label(val name: String)
            fun row(): Any { class Row { @get:Label("$getter") val n = 1 }; return Row() }
            fun result() = "" + row().javaClass.getMethod("getN").getAnnotation(Label::class.java) +
                Class.forName("sample.UtilKt").getAnnotation(Label::class.java)
            // FILE: sample/Util.kt
            @file:Label("$file")
            fun util() = 1
            """
        val a = version("a", "a")
        assertContains(refusal(a, version("b", "a")), "has annotations that the app can read")
        assertContains(
            refusal(a, version("a", "b")),
            "Util.kt:1: the annotations of this file are new or changed",
        )
    }

    @Test
    fun `annotations of a file with the same names and other spaces`() {
        fun classes(name: String) =
            """
// FILE: $name/Classes.kt
package $name
class Item
@Target(AnnotationTarget.FILE)
annotation class Label(
    val text: String = "",
    val type: kotlin.reflect.KClass<*> = Any::class,
)
"""
        fun manifests(annotation: String): String {
            val app =
                Modules(
                    """
// MODULE: app
fun result() = ""
// FILE: sample/Util.kt
@file:$annotation
fun util() = 1""" +
                        classes("one") +
                        classes("two")
                )
            app.compileHost()
            return app.manifests().toString()
        }
        val all =
            listOf(
                "one.Label(\"a b\")",
                "one.Label(\"a  b\")",
                "two.Label(\"a b\")",
                "one.Label(type = one.Item::class)",
                "one.Label(type = two.Item::class)",
            )
        assertEquals(all.size, all.map(::manifests).toSet().size)
    }

    @Test
    fun `a call without values for a vararg gets another type`() {
        fun version(type: String) =
            """
            // MODULE: app
            fun <T> many(vararg all: T): Any = all
            inline fun <T> quick(vararg all: T): Any = all
            fun others() = arrayOf(1).size + arrayOf("").size + arrayOf(arrayOf(1)).size
            fun result() = many<$type>().javaClass.name + quick<$type>().javaClass.name + others()
            """
        assertUpdateMatchesNative(version("Int"), version("String"))
        assertUpdateMatchesNative(version("Int"), version("Array<Int>"))
    }
}
