package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Every test builds a small app in version A with the plugin, turns version B into a patch, loads
 * the patch into the compiled version A and compares it with a native build of version B.
 */
class PatchTest {
    @Test
    fun `patched app behaves like the native build of the new version`() {
        val a =
            """
            data class Item(val name: String, val price: Int)
            fun items() = listOf(Item("tea", 3), Item("cake", 5), Item("juice", 4))
            fun total(items: List<Item>): Int = items.sumOf { it.price }
            fun result(): String = items().joinToString { it.name } + " = " + total(items())
            """
        val b =
            """
            data class Item(val name: String, val price: Int, val count: Int = 2)
            sealed interface Discount { data class Percent(val value: Int) : Discount; object None : Discount }
            fun items() = listOf(Item("tea", 3), Item("cake", 5, count = 1), Item("juice", 4))
            fun discount(sum: Int): Discount = if (sum > 15) Discount.Percent(10) else Discount.None
            fun total(items: List<Item>): Int {
                val sum = items.sumOf { it.price * it.count }
                return when (val d = discount(sum)) { is Discount.Percent -> sum - sum * d.value / 100; Discount.None -> sum }
            }
            fun result(): String = items().joinToString { it.name } + " = " + total(items()) + " " + items().first()
            """
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `changed composable keeps state and recomposes`() {
        val a =
            composeApp(
                """
                @Composable fun App() { Text("count " + Store.count) }
                """
            )
        val b =
            composeApp(
                """
                @Composable fun Row(label: String) { Text("> " + label) }
                @Composable fun App() {
                    val start = remember { Store.count }
                    Text("count " + Store.count + " since " + start)
                    if (Store.count > 0) Row("more than zero")
                }
                """
            )
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `removed init block does not run any more`() {
        val a =
            """
            val log = ArrayList<String>()
            class Tracker(val name: String) { init { log.add("created " + name) } }
            fun result(): String { val t = Tracker("x"); return t.name + log }
            """
        val b =
            """
            val log = ArrayList<String>()
            class Tracker(val name: String)
            fun result(): String { val t = Tracker("x"); return t.name + log }
            """
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `new subclass of a class whose method names and parameter types look alike`() {
        val a =
            """
            open class Buffer { open fun get(index: Long): Int = 1; open fun getLong(): Long = 2L }
            fun buffer() = Buffer()
            fun result(): String = buffer().let { "" + it.get(0L) + it.getLong() }
            """
        val b =
            """
            open class Buffer { open fun get(index: Long): Int = 1; open fun getLong(): Long = 2L }
            class Small : Buffer() { override fun get(index: Long) = 5 }
            fun buffer(): Buffer = Small()
            fun result(): String = buffer().let { "" + it.get(0L) + it.getLong() }
            """
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `two files with the same name of which one has only classes`() {
        fun app(mark: String) =
            """
            fun result(): String = Cast("tv").label() + describe()
            // FILE: common/Cast.kt
            class Cast(private val name: String) { private fun secret() = name + name; fun label() = secret() + "$mark" }
            // FILE: jvm/Cast.kt
            fun describe() = "$mark"
            """
        assertPatchMatchesNative(app("?"), app("!"))
    }

    @Test
    fun `suspend calls inside inline functions of the standard library`() {
        fun app(extra: Int) =
            """
            class NameArray(val names: List<String>)
            suspend fun load(x: Int): List<Int> { yield(); return listOf(x, x + $extra) }
            suspend fun name(x: Int): String { yield(); return "n" + x }
            fun result(): String = runBlocking {
                val loaded = listOf(1, 2).flatMap { load(it) }
                val seen = loaded.mapTo(LinkedHashSet()) { name(it) }
                val names = NameArray(buildList { for (x in loaded) add(name(x)); addAll(seen) })
                val lengths = buildMap { for (n in names.names) put(n, name(n.length)) }
                val sequence = listOf(1, 2).flatMap { x -> sequenceOf(x, x * $extra) }
                val fallback = listOf("", "a").map { it.ifEmpty { name(7) } + " ".ifBlank { name(8) } }
                val noItems = emptyList<String>().ifEmpty { listOf(name(9)) } + mapOf(1 to 2).ifEmpty { mapOf(3 to $extra) }
                listOf(loaded, seen, names.names, lengths, sequence, fallback, noItems, names.names.onEach { name(1) }.size).toString()
            }
            """
        assertPatchMatchesNative(app(1), app(3))
    }

    @Test
    fun `protected members of library classes`() {
        fun app(mark: String, extra: String = "") =
            """
            open class Names : java.util.LinkedHashMap<String, Int>(4, 0.75f, true) {
                override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Int>?): Boolean = size > 2
            }
            open class Text(s: String) : java.io.FilterInputStream(s.byteInputStream()) {
                fun direct(): String = "$mark" + `in`.read()
                fun swap(s: String) { `in` = s.byteInputStream() }
                val later: () -> Int = { `in`.read() }
            }
            open class Loader : java.net.URLClassLoader(arrayOf()) {
                fun look(name: String) = "$mark" + (findLoadedClass(name) == null) + { getPackage(name) == null }()
            }
            $extra
            fun text(): Text = ${if (extra.isEmpty()) "Text(\"abc\")" else "Upper(\"abc\")"}
            fun names(): Names = ${if (extra.isEmpty()) "Names()" else "Few()"}
            fun result(): String {
                val t = text()
                val s = t.direct() + t.later()
                t.swap("xyz")
                val n = names().apply { put("a", 1); put("b", 2); put("c", 3) }
                return s + t.direct() + n + Loader().look("none")
            }
            """
        assertPatchMatchesNative(app("?"), app("!"))
        assertPatchMatchesNative(
            app("?"),
            app(
                "!",
                """
                class Upper(s: String) : Text(s) { init { `in` = ("-" + s).byteInputStream() } }
                class Few : Names() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Int>?): Boolean = size > 1 }
                """,
            ),
        )
    }

    @Test
    fun `new calls into libraries that the app already uses`() {
        val a =
            """
            fun price() = java.math.BigDecimal("1.50")
            fun result(): String = runBlocking { delay(1); "" + price() }
            """
        val b =
            """
            fun price() = java.math.BigDecimal("1.50")
            fun result(): String = runBlocking {
                val answer = CompletableDeferred<String>()
                val job = async(CoroutineName("new")) { answer.complete("done"); answer.await() }
                "" + withTimeoutOrNull(1000) { job.await() } + price().negate().stripTrailingZeros().scale()
            }
            """
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `new calls of inline functions of the standard library`() {
        val a =
            """
            val names = listOf("Bo - Song", "Al - Tune")
            fun result(): String = names.toString()
            """
        val b =
            """
            val names = listOf("Bo - Song", "Al - Tune")
            fun result(): String {
                val parts = names.map { it.split(Regex(" - "), 2) }
                val lengths = parts.sumOf { it[1].length }
                val byName = parts.sortedByDescending { it[0] }.associateBy({ it[0] }, { it[1].uppercase() })
                val (long, short) = parts.partition { it[1].length > 4 }
                return buildString { append(byName); append(lengths); append(long); append(short.maxByOrNull { it[0] }) }
            }
            """
        assertPatchMatchesNative(a, b, Build.DEFAULTS)
    }

    @Test
    fun `suspend calls inside many inline functions of collections`() {
        val a =
            """
            suspend fun up(i: Int): Int { delay(1); return i + 1 }
            fun result(): String = runBlocking { "" + up(1) + kotlinx.coroutines.channels.Channel<Int>(3).also { it.trySend(1); it.close() }.receive() }
            """
        val b =
            """
            suspend fun up(i: Int): Int { delay(1); return i + 1 }
            fun result(): String = runBlocking {
                val l = listOf(1, 2, 3, 4)
                val c = kotlinx.coroutines.channels.Channel<Int>(3)
                c.trySend(5); c.trySend(6); c.close()
                var received = 0
                c.consumeEach { received += up(it) }
                val m = mapOf("a" to 1, "b" to 2)
                listOf<Any?>(
                    received,
                    l.firstNotNullOfOrNull { if (up(it) > 2) "n" + it else null },
                    l.lastOrNull { up(it) < 4 }, l.indexOfLast { up(it) == 3 }, l.single { up(it) == 3 }, l.singleOrNull { up(it) > 3 },
                    l.filterIndexed { i, x -> up(i) + x > 4 }, l.takeWhile { up(it) < 4 }, l.dropWhile { up(it) < 4 }, l.distinctBy { up(it) % 2 },
                    l.foldIndexed(0) { i, s, x -> s + i * up(x) }, l.associateBy({ up(it) }, { up(it) * 2 }), l.groupBy({ up(it) % 2 }, { up(it) }),
                    l.sumOf { up(it) }, l.sumOf { up(it).toLong() }, l.sumOf { up(it) / 2.0 }, l.zip(l) { x, y -> up(x) * y }, l.getOrElse(9) { up(it) },
                    m.map { it.key + up(it.value) }, m.mapValues { up(it.value) }, m.filter { up(it.value) > 2 }, m.filterValues { up(it) > 2 }, m.any { up(it.value) > 2 },
                    arrayOf(1, 2).filter { up(it) > 2 },
                    try { l.single { up(it) > 3 } } catch (e: IllegalArgumentException) { e.message },
                    try { l.firstNotNullOf { if (up(it) > 9) 1 else null } } catch (e: NoSuchElementException) { e.message },
                ).toString()
            }
            """
        assertPatchMatchesNative(a, b, Build.DEFAULTS)
    }

    @Test
    fun `functions that differ only in the type arguments of their parameters`() {
        fun app(mark: String, calls: String) =
            """
            class Artist(val name: String)
            class Song(val title: String)
            @JvmName("artists") fun Iterable<Artist>.names(): String = joinToString { it.name }
            @JvmName("songs") fun Iterable<Song>.names(): String = joinToString { it.title }
            @get:JvmName("firstArtist") val List<Artist>.first: String get() = this[0].name
            @get:JvmName("firstSong") val List<Song>.first: String get() = this[0].title
            object Texts {
                @JvmName("a") fun of(list: List<Artist>): String = "$mark" + list.first
                @JvmName("s") fun of(list: List<Song>): String = "-" + list.first
            }
            val artists = listOf(Artist("Ada"), Artist("Bo"))
            val songs = listOf(Song("One"), Song("Two"))
            fun result(): String = artists.names() + songs.names() + artists.first + songs.first + Texts.of(artists) + Texts.of(songs)$calls
            """
        val report =
            assertPatchMatchesNative(
                app("?", ""),
                app(
                    "!",
                    " + listOf(1, 2).average() + listOf(1L, 4L).average() + listOf(1.5, 2.0).average() + arrayOf(3f, 4f).average()",
                ),
                Build.DEFAULTS,
            )
        assertFalse("~ sample/names" in report, report)
        assertContains(report, "changed 2,")
    }

    @Test
    fun `unchanged file that uses a library which the finished app may not contain`() {
        fun source(mark: String) =
            """
            fun label() = "$mark"
            fun result(): String = label() + sum()
            // FILE: Sum.kt
            private val sums = java.util.zip.CRC32()
            fun sum(): Long = sums.value
            class Sums(val all: List<java.util.zip.CRC32>)
            """
        val app = Build(source("a"), absent = listOf("java.util.zip"))
        app.compileHost()
        val report = app.compilePatch(source("b"))
        assertContains(report, "label()")
        assertFalse("sum" in report.lowercase(), report)
        assertEquals("b0", app.run(app.host, patched = true))
    }

    @Test
    fun `copy of a data class of a library with some of its values`() {
        val a =
            """
            val pair = Pair("a", 1)
            fun result(): String = pair.copy(first = "b").toString()
            """
        val b =
            """
            val pair = Pair("a", 1)
            val triple = Triple(1L, "x", 2.5).copy(second = "y")
            var calls = 0
            fun next(): Pair<String, Int> { calls++; return pair }
            fun result(): String = pair.copy(second = 2).toString() + next().copy(first = "c") + triple + triple.copy(1L, third = 1.5) + calls
            """
        assertPatchMatchesNative(a, b, Build.DEFAULTS)
    }

    @Test
    fun `new top-level value made of library values`() {
        val a =
            """
            val start = CoroutineName("a")
            fun result(): String = start.name + start.name
            """
        val b =
            """
            val start = CoroutineName("a")
            val named = start.copy(name = "b")
            fun result(): String = start.name + named.name
            """
        assertPatchMatchesNative(a, b)
    }

    @Test
    fun `top-level property that moved to another file`() {
        val property = "val names = arrayListOf(\"a\")\nval size get() = names.size\n"
        val same = "fun more(): String { names.add(\"b\"); return names.toString() + size }\n"
        assertPatchMatchesNative(
            "${property}fun result(): String = more()\n// FILE: Other.kt\n$same",
            "fun result(): String = \"moved \" + more()\n// FILE: Other.kt\n$same$property",
        )
    }

    @Test
    fun `suspend super call`() {
        fun app(mark: String) =
            """
            interface Dao { suspend fun load(x: Int): String { yield(); return "dao" + x } }
            open class Base : Dao { override suspend fun load(x: Int): String { yield(); return "base" + super.load(x) } }
            class Impl : Base() {
                private suspend fun <T> transaction(block: suspend () -> T): T { yield(); return block() }
                override suspend fun load(x: Int): String = transaction { "$mark" + super@Impl.load(x) }
            }
            fun result(): String = runBlocking { Impl().load(4) }
            """
        assertPatchMatchesNative(app("?"), app("!"))
    }

    @Test
    fun `new and changed texts`() {
        fun app(result: String, vararg texts: Pair<String, String>): String {
            val file = StringBuilder("version:0\n")
            val accessors = ArrayList<String>()
            for ((key, text) in texts) {
                val record = "string|$key|$text"
                accessors.add(
                    "@delegate:ResourceContentHash(${text.hashCode()})\n" +
                        "val $key: StringResource by lazy { StringResource(setOf(ResourceItem(" +
                        "setOf(), \"\${MD}values/strings.commonMain.cvr\", ${file.length}, ${record.length}))) }\n"
                )
                file.append(record).append('\n')
            }
            // Compose starts another file after a fixed number of texts
            val files =
                accessors.chunked(2).withIndex().joinToString("") { (i, part) ->
                    "// FILE: Texts$i.kt\nimport org.jetbrains.compose.resources.*\n" +
                        "private const val MD = \"composeResources/sample/\"\n${part.joinToString("")}"
                }
            return "import org.jetbrains.compose.resources.*\nfun result(): String = runBlocking { $result }\n" +
                "$files// FILE: composeResources/values/strings.commonMain.cvr\n$file// FILE: Library.kt\n$TEXT_LIBRARY"
        }
        assertPatchMatchesNative(
            app(
                "getString(cancel) + getString(hello) + getString(ok)",
                "cancel" to "Cancel",
                "hello" to "Hello",
                "ok" to "OK",
            ),
            app(
                "getString(added) + getString(cancel) + getString(hello) + getString(ok)",
                "added" to "Something new",
                "cancel" to "Cancel",
                "hello" to "Good morning",
                "ok" to "OK",
            ),
        )
    }

    @Test
    fun `a text that only moved in its file is not a change`() {
        fun title(place: Int) =
            """
            @delegate:ResourceContentHash(7)
            val title: StringResource by lazy { StringResource(ResourceItem("de", ${place}L)) }
            """
        fun app(mark: String, first: String, second: String, help: Int) =
            """
            import org.jetbrains.compose.resources.*
            fun packed(place: String) = lazy { StringResource(ResourceItem("de", place.toLong())) }
            fun result(): String = "$mark" + title.item.offset + " " + help.item.offset
            // FILE: Texts0.kt
            import org.jetbrains.compose.resources.*
            $first
            // FILE: Texts1.kt
            import org.jetbrains.compose.resources.*
            $second
            @delegate:ResourceContentHash(8)
            val help: StringResource by packed("$help")
            // FILE: Resources.kt
            package org.jetbrains.compose.resources
            annotation class ResourceContentHash(val hash: Int)
            class ResourceItem(val language: String, val offset: Long)
            class StringResource(val item: ResourceItem)
            """
        val removed =
            """
            @delegate:ResourceContentHash(6)
            val removed: StringResource by lazy { StringResource(ResourceItem("de", 10L)) }
            """
        val app = Build(app("old ", removed, title(20), 40))
        app.compileHost()
        assertContains(app.compilePatch(app("new ", title(10), "", 30)), "changed 1, new 0")
        // the installed app reads its own file, where the texts are still at their old places
        assertEquals("new 20 40", app.run(app.host, patched = true))
    }

    @Test
    fun `multi-line constants are not mistaken for changes`() {
        fun app(mark: String) =
            """
            const val QUERY = "select\\n  total\\tfrom event"
            fun result(): String = "$mark" + QUERY
            """
        val app = Build(app("?"))
        app.compileHost()
        assertContains(app.compilePatch(app("!")), "changed 1, new 0")
    }

    @Test
    fun `parts of the standard library that the installed app did not use`() {
        assertPatchMatchesNative(
            "fun result(): String = \"a\"",
            """
            import kotlin.time.Duration.Companion.minutes
            import kotlin.time.TimeMark
            import kotlin.time.TimeSource
            fun result(): String {
                val start: TimeMark = TimeSource.Monotonic.markNow() + 2.minutes
                val none: TimeMark? = null
                val left = listOfNotNull(start, none).maxOfOrNull { -it.elapsedNow() }
                return "b" + left?.inWholeMinutes + kotlin.random.Random(1).nextInt(5) +
                    kotlin.io.encoding.Base64.encode("text".encodeToByteArray())
            }
            """,
            Build.DEFAULTS,
        )
    }

    @Test
    fun `other combinations of optional parameters than in the installed app`() {
        fun app(style: String, stroke: String) =
            """
            import androidx.compose.ui.graphics.Color
            import androidx.compose.ui.graphics.StrokeCap
            import androidx.compose.ui.graphics.drawscope.Stroke
            import androidx.compose.ui.text.SpanStyle
            import androidx.compose.ui.text.TextStyle
            import androidx.compose.ui.text.font.FontStyle
            import androidx.compose.ui.text.font.FontWeight
            import androidx.compose.ui.text.style.TextAlign
            import androidx.compose.ui.unit.sp
            fun stroke(s: Stroke) = "" + s.width + s.miter + s.cap + s.join + s.pathEffect
            fun result(): String = "" + $style + stroke($stroke)
            """
        assertPatchMatchesNative(
            app("TextStyle(fontSize = 3.sp)", "Stroke(1f)"),
            app(
                """
                TextStyle(color = Color.Red, fontWeight = FontWeight.Bold, lineHeight = 4.sp)
                    .copy(fontSize = 5.sp, fontStyle = FontStyle.Italic, textAlign = TextAlign.End) +
                    SpanStyle(fontSize = 6.sp, letterSpacing = 1.sp, background = Color.Blue)
                """
                    .trimIndent(),
                "Stroke(miter = 2f, cap = StrokeCap.Round)",
            ),
            Build.DEFAULTS,
        )
    }

    @Test
    fun `start values that only read the time or the system can be removed`() {
        assertPatchMatchesNative(
            """
            val started = System.nanoTime()
            val system: String = checkNotNull(System.getProperty("os.version")) { "unknown" }
            val number = kotlin.random.Random.nextInt()
            fun result(): String = "a" + (started > 0) + system.isEmpty() + (number == number)
            """,
            """
            val name: String = checkNotNull(System.getProperty("os.name")) { "unknown" }
            fun result(): String = "b" + name.isEmpty()
            """,
        )
    }
}

/** What Overdub needs from the resource library of Compose. */
private val TEXT_LIBRARY =
    """
    package org.jetbrains.compose.resources
    annotation class ExperimentalResourceApi
    annotation class InternalResourceApi
    annotation class ResourceContentHash(val hash: Int)
    class ResourceItem(val qualifiers: Set<String>, val path: String, val offset: Long, val size: Long)
    class StringResource(val items: Set<ResourceItem>)
    interface ResourceReader {
        suspend fun read(path: String): ByteArray
        suspend fun readPart(path: String, offset: Long, size: Long): ByteArray
        fun getUri(path: String): String
    }
    object AppFiles : ResourceReader {
        override suspend fun read(path: String) =
            AppFiles::class.java.classLoader.getResourceAsStream(path)!!.readBytes()
        override suspend fun readPart(path: String, offset: Long, size: Long) =
            read(path).copyOfRange(offset.toInt(), (offset + size).toInt())
        override fun getUri(path: String) = path
    }
    private val loaded = HashMap<String, String>()
    internal suspend fun getStringItem(item: ResourceItem, reader: ResourceReader): String =
        loaded.getOrPut(item.path + "/" + item.offset + "-" + item.size) {
            reader.readPart(item.path, item.offset, item.size).decodeToString().substringAfterLast('|')
        }
    suspend fun getString(resource: StringResource): String = getStringItem(resource.items.first(), AppFiles)
    suspend fun readResourceBytes(path: String): ByteArray = AppFiles.read(path)
    object Res {
        suspend fun readBytes(path: String): ByteArray = readResourceBytes("composeResources/sample/" + path)
    }
    """
        .trimIndent()
