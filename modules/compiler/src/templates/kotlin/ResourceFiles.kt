@file:OptIn(
    ExperimentalResourceApi::class,
    InternalResourceApi::class,
    OverdubCompilerApi::class,
)

package at.quickme.overdub.templates

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.withCompositionLocal
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import at.quickme.overdub.OverdubCompilerApi
import at.quickme.overdub.ResourceFile
import at.quickme.overdub.UpdateResources
import kotlin.concurrent.Volatile
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.Font as composeFont
import org.jetbrains.compose.resources.FontResource
import org.jetbrains.compose.resources.InternalResourceApi
import org.jetbrains.compose.resources.LocalResourceReader
import org.jetbrains.compose.resources.MissingResourceException
import org.jetbrains.compose.resources.Resource
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.ResourceItem
import org.jetbrains.compose.resources.ResourceReader
import org.jetbrains.compose.resources.getDrawableResourceBytes as composeDrawableBytes
import org.jetbrains.compose.resources.getFontResourceBytes as composeFontBytes
import org.jetbrains.compose.resources.imageResource as composeImage
import org.jetbrains.compose.resources.painterResource as composePainter
import org.jetbrains.compose.resources.readResourceBytes as composeBytes
import org.jetbrains.compose.resources.rememberResourceEnvironment
import org.jetbrains.compose.resources.vectorResource as composeVector

// The store build calls these functions wherever the app calls those of Compose with the same name,
// so that native code and updates find the files of an update. Without one they only pass the call
// on. The compiler plugin knows them by name, see `ResourceCalls`.

@Composable
internal fun painterResource(resource: DrawableResource): Painter =
    if (UpdateResources.isEmpty) composePainter(resource)
    else withUpdate { composePainter(updated(resource)) }

@Composable
internal fun imageResource(resource: DrawableResource): ImageBitmap =
    if (UpdateResources.isEmpty) composeImage(resource)
    else withUpdate { composeImage(updated(resource)) }

@Composable
internal fun vectorResource(resource: DrawableResource): ImageVector =
    if (UpdateResources.isEmpty) composeVector(resource)
    else withUpdate { composeVector(updated(resource)) }

@Composable
internal fun Font(
    resource: FontResource,
    weight: FontWeight = FontWeight.Normal,
    style: FontStyle = FontStyle.Normal,
    variationSettings: FontVariation.Settings = FontVariation.Settings(weight, style),
): Font {
    if (UpdateResources.isEmpty) return composeFont(resource, weight, style, variationSettings)
    val item = itemFor(resource)
    val file = UpdateResources.find(pathOf(item))
    if (file?.needsDisk == true) {
        val font =
            remember(file, weight, style, variationSettings) {
                fontOf(file, weight, style, variationSettings)
            }
        return font ?: composeFont(resource, weight, style, variationSettings)
    }
    val updated =
        remember(file, item, resource) {
            file?.let { FontResource(it.name, setOf(item.copy(path = it.name))) } ?: resource
        }
    return withUpdate { composeFont(updated, weight, style, variationSettings) }
}

internal suspend fun getDrawableResourceBytes(
    environment: ResourceEnvironment,
    resource: DrawableResource,
): ByteArray = updated(resource, environment) ?: composeDrawableBytes(environment, resource)

internal suspend fun getFontResourceBytes(
    environment: ResourceEnvironment,
    resource: FontResource,
): ByteArray = updated(resource, environment) ?: composeFontBytes(environment, resource)

/** `Res.readBytes`. */
internal suspend fun readResourceBytes(path: String): ByteArray {
    val file = UpdateResources.at(path) ?: return composeBytes(path)
    if (file.isRemoved) throw MissingResourceException(path)
    return file.read()
}

private fun updated(resource: Resource, environment: ResourceEnvironment): ByteArray? =
    if (UpdateResources.isEmpty) null
    else UpdateResources.find(pathOf(itemOf(resource, environment)))?.read()

/**
 * The image of the update for this language, theme and screen, or the same one if it has none.
 * Compose keeps what it has loaded under the path, so the new one needs a path of its own.
 */
@Composable
private fun updated(resource: DrawableResource): DrawableResource {
    val item = itemFor(resource)
    val file = UpdateResources.find(pathOf(item))
    return remember(file, item, resource) {
        file?.let { DrawableResource(it.name, setOf(item.copy(path = it.name))) } ?: resource
    }
}

@Composable
private fun itemFor(resource: Resource): ResourceItem {
    val environment = rememberResourceEnvironment()
    return remember(resource, environment) { itemOf(resource, environment) }
}

/** Compose reads images and fonts with the reader that it finds here. */
@Composable
private fun <T> withUpdate(read: @Composable () -> T): T {
    val app = LocalResourceReader.current
    val reader = remember(app) { UpdateReader(app) }
    return withCompositionLocal(LocalResourceReader provides reader) { read() }
}

private class UpdateReader(private val app: ResourceReader) : ResourceReader by app {
    override suspend fun read(path: String): ByteArray =
        UpdateResources.named(path)?.read() ?: app.read(path)
}

/**
 * On Android two fonts made from the same file are not equal, and each of them loads it again. Only
 * the last ones: a font with an axis that moves is another one in every frame.
 */
@Volatile private var fonts = emptyList<Pair<List<Any>, Font>>()

private const val MAX_FONTS = 32

private fun fontOf(
    file: ResourceFile,
    weight: FontWeight,
    style: FontStyle,
    settings: FontVariation.Settings,
): Font? {
    val key = listOf(file.name, weight, style, settings)
    val known = fonts.firstOrNull { it.first == key }
    if (known != null) return known.second
    val font = fontOnDisk(file, weight, style, settings) ?: return null
    fonts = fonts.takeLast(MAX_FONTS - 1) + (key to font)
    return font
}

/**
 * Compose for Android reads fonts from the assets, not with the reader. There the compiler plugin
 * lets this return the font from a file, or null if there is none.
 */
@Suppress("UNUSED_PARAMETER", "FunctionOnlyReturningConstant")
private fun fontOnDisk(
    file: ResourceFile,
    weight: FontWeight,
    style: FontStyle,
    settings: FontVariation.Settings,
): Font? = null

/** Which file it is depends on the language, the theme and the screen. Compose does not tell. */
@Suppress("UNUSED_PARAMETER")
private fun itemOf(resource: Resource, environment: ResourceEnvironment): ResourceItem =
    error("The compiler plugin replaces this.")

@Suppress("UNUSED_PARAMETER", "FunctionOnlyReturningConstant")
private fun pathOf(item: ResourceItem): String = ""
