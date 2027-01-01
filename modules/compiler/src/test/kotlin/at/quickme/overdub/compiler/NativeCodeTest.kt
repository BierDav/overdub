package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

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
        assertContains(refusal(tokens(), tokens(word = "a")), "Token looks for the type in its <…>")
    }

    @Test
    fun `code with a type token goes on next to an update`() {
        assertUpdateMatchesNative(tokens(), tokens(other = "new", more = " + 1"))
    }
}
