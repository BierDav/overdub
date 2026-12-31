package at.quickme.overdub.compiler

/**
 * As much of the resource library of Compose as Overdub has to do with. Its images and fonts are
 * texts. Fonts are like on Android, which reads them from the assets of the app.
 */
internal object SmallResources {
    /** The generated accessor of `drawable/<name>.png` or `font/<name>.ttf`. */
    fun accessor(kind: String, name: String, content: String): String {
        val type = if (kind == "drawable") "DrawableResource" else "FontResource"
        val file = "$kind/$name.${if (kind == "drawable") "png" else "ttf"}"
        return """
            // FILE: $name.kt
            import org.jetbrains.compose.resources.*
            private const val MD = "composeResources/sample/"
            @delegate:ResourceContentHash(${content.hashCode()})
            val Res.$kind.$name: $type by lazy {
                $type("$kind:$name", setOf(ResourceItem(setOf(), "${'$'}{MD}$file", -1, -1)))
            }
            ${file(file, content)}"""
            .trimIndent()
    }

    /** The generated accessor of the only text of the app. */
    fun text(name: String, content: String): String {
        val record = "string|$name|$content"
        return """
            // FILE: $name.kt
            import org.jetbrains.compose.resources.*
            private const val MD = "composeResources/sample/"
            @delegate:ResourceContentHash(${content.hashCode()})
            val Res.string.$name: StringResource by lazy {
                StringResource("string:$name", "$name", setOf(ResourceItem(setOf(), "${'$'}{MD}values/strings.commonMain.cvr", 10, ${record.length})))
            }
            ${file("values/strings.commonMain.cvr", "version:0\n$record")}"""
            .trimIndent()
    }

    fun file(path: String, content: String) = "\n// FILE: composeResources/$path\n$content"

    /** An app that uses all of it: [code] and the files that follow. */
    fun app(code: String, vararg files: String, library: String = LIBRARY): String =
        "import org.jetbrains.compose.resources.*\nimport androidx.compose.ui.graphics.painter.Painter\n" +
            code.trimIndent() +
            "\n" +
            files.joinToString("\n") +
            "\n// FILE: Res.kt\n$RES${filesOf(library)}"

    /** The library as files of a module. */
    fun filesOf(library: String = LIBRARY) =
        "\n// FILE: Library.kt\n$library\n// FILE: Android.kt\n$ANDROID\n// FILE: Assets.kt\n$ASSETS\n// FILE: Vector.kt\n$VECTOR"

    val LIBRARY =
        """
        package org.jetbrains.compose.resources
        import androidx.compose.runtime.*
        import androidx.compose.ui.geometry.Size
        import androidx.compose.ui.graphics.ImageBitmap
        import androidx.compose.ui.graphics.drawscope.DrawScope
        import androidx.compose.ui.graphics.painter.Painter
        import androidx.compose.ui.graphics.vector.ImageVector
        import androidx.compose.ui.text.font.*
        import kotlinx.coroutines.runBlocking

        annotation class ExperimentalResourceApi
        annotation class InternalResourceApi
        annotation class ResourceContentHash(val hash: Int)
        class ResourceEnvironment
        data class ResourceItem(
            internal val qualifiers: Set<String>, internal val path: String,
            internal val offset: Long, internal val size: Long,
        )
        sealed class Resource(internal val id: String, internal val items: Set<ResourceItem>) {
            override fun equals(other: Any?) = other is Resource && other.id == id
            override fun hashCode() = id.hashCode()
        }
        class DrawableResource(id: String, items: Set<ResourceItem>) : Resource(id, items)
        class FontResource(id: String, items: Set<ResourceItem>) : Resource(id, items)
        class StringResource(id: String, val key: String, items: Set<ResourceItem>) : Resource(id, items)
        internal fun Resource.getResourceItemByEnvironment(environment: ResourceEnvironment): ResourceItem = items.first()

        class MissingResourceException(path: String) : Exception("Missing resource with path: " + path)
        interface ResourceReader {
            suspend fun read(path: String): ByteArray
            suspend fun readPart(path: String, offset: Long, size: Long): ByteArray
            fun getUri(path: String): String
        }
        internal object AppFiles : ResourceReader {
            override suspend fun read(path: String) =
                (AppFiles::class.java.classLoader.getResourceAsStream(path) ?: throw MissingResourceException(path)).readBytes()
            override suspend fun readPart(path: String, offset: Long, size: Long) =
                read(path).copyOfRange(offset.toInt(), (offset + size).toInt())
            override fun getUri(path: String) = "file:" + path
        }
        val LocalResourceReader = staticCompositionLocalOf<ResourceReader> { AppFiles }
        @Composable fun rememberResourceEnvironment() = remember { ResourceEnvironment() }

        class Picture(val text: String) : Painter() {
            override val intrinsicSize get() = Size.Unspecified
            override fun DrawScope.onDraw() {}
        }
        private val loaded = HashMap<String, Picture>()
        @Composable fun painterResource(resource: DrawableResource): Painter {
            val reader = LocalResourceReader.current
            val environment = rememberResourceEnvironment()
            return remember(resource, reader, environment) {
                val path = resource.getResourceItemByEnvironment(environment).path
                loaded.getOrPut(path) { Picture(runBlocking { reader.read(path) }.decodeToString().trim()) }
            }
        }
        private val texts = HashMap<String, String>()
        internal suspend fun getStringItem(item: ResourceItem, reader: ResourceReader): String =
            texts.getOrPut(item.path + "/" + item.offset + "-" + item.size) {
                reader.readPart(item.path, item.offset, item.size).decodeToString().substringAfterLast('|')
            }
        @Composable fun stringResource(resource: StringResource): String {
            val reader = LocalResourceReader.current
            return remember(resource) { runBlocking { getStringItem(resource.items.first(), reader) } }
        }
        @Composable fun imageResource(resource: DrawableResource): ImageBitmap = error("not needed")
        @Composable fun vectorResource(resource: DrawableResource): ImageVector = error("not needed")
        fun preload(resource: DrawableResource) = resource.toString().length
        fun load(model: Any?) = model.toString().length
        fun loadAll(vararg models: Any?) = models.size
        fun <T> loadOf(model: T) = model.toString().length
        fun loadList(models: List<Any?>) = models.size
        interface Mapper { fun map(): Any? }
        interface Tab { val icon: DrawableResource }
        fun interface Source { fun icon(): DrawableResource }
        interface Entry { val icon: DrawableResource? }
        open class Theme { open val logo: DrawableResource? = null }
        @Composable fun Avatar(model: Any?) { remember(model) { model.toString() } }
        @Composable fun isDark(): Boolean = remember { true }
        class Header { var icon: DrawableResource? = null }
        fun button(text: String, icon: DrawableResource? = null) = text.length
        @Composable fun Button(text: String, icon: DrawableResource? = null) { remember(icon) { text } }
        @Composable fun <T> textOf(value: T) = (painterResource(value as DrawableResource) as Picture).text
        @Composable fun Font(
            resource: FontResource, weight: FontWeight = FontWeight.Normal, style: FontStyle = FontStyle.Normal,
            variationSettings: FontVariation.Settings = FontVariation.Settings(weight, style),
        ): Font {
            val environment = rememberResourceEnvironment()
            val path = remember(resource, environment) { resource.getResourceItemByEnvironment(environment).path }
            return Font(path, android.content.res.AssetManager(), weight, style, variationSettings)
        }

        suspend fun getDrawableResourceBytes(environment: ResourceEnvironment, resource: DrawableResource): ByteArray =
            AppFiles.read(resource.getResourceItemByEnvironment(environment).path)
        suspend fun getFontResourceBytes(environment: ResourceEnvironment, resource: FontResource): ByteArray =
            AppFiles.read(resource.getResourceItemByEnvironment(environment).path)
        suspend fun readResourceBytes(path: String): ByteArray = AppFiles.read(path)
        fun getResourceUri(path: String): String = AppFiles.getUri(path)
        """
            .trimIndent()

    /** Compose generates it into the app. */
    val RES =
        """
        import org.jetbrains.compose.resources.*
        object Res {
            suspend fun readBytes(path: String): ByteArray = readResourceBytes("composeResources/sample/" + path)
            fun getUri(path: String): String = getResourceUri("composeResources/sample/" + path)
            object drawable
            object font
            object string
        }
        """
            .trimIndent()

    private val ANDROID =
        """
        package androidx.compose.ui.text.font
        import java.io.File

        class TextFont(val text: String, override val weight: FontWeight, override val style: FontStyle) : Font
        fun Font(
            path: String, assetManager: android.content.res.AssetManager, weight: FontWeight = FontWeight.Normal,
            style: FontStyle = FontStyle.Normal, variationSettings: FontVariation.Settings = FontVariation.Settings(weight, style),
        ): Font = TextFont("asset " + assetManager.open(path), weight, style)
        fun Font(
            file: File, weight: FontWeight = FontWeight.Normal, style: FontStyle = FontStyle.Normal,
            variationSettings: FontVariation.Settings = FontVariation.Settings(weight, style),
        ): Font = TextFont("file " + file.readText().trim(), weight, style)
        """
            .trimIndent()

    /** In a part of Compose that the tests do not need for anything else. */
    private const val VECTOR = "package androidx.compose.ui.graphics.vector\nclass ImageVector"

    private val ASSETS =
        """
        package android.content.res
        class AssetManager {
            fun open(path: String): String =
                (AssetManager::class.java.classLoader.getResourceAsStream(path) ?: error("Missing asset ${'$'}path"))
                    .readBytes().decodeToString().trim()
        }
        """
            .trimIndent()
}
