package at.quickme.overdub

import kotlin.concurrent.Volatile

/**
 * A file of Compose that an update brings: an image, a font or one from `files/`. It stays where it
 * is in the update, and only who reads it gets a copy.
 *
 * @property path where the installed app would have it, such as
 *   `composeResources/app.generated.resources/drawable/icon.png`
 * @property name another path, made from its content. Compose keeps what it has read under the
 *   path, so two versions of a file must not have the same one. Empty if the update removes the
 *   file.
 */
class ResourceFile
internal constructor(
    val path: String,
    val name: String,
    private val update: ByteArray,
    private val start: Int,
    val size: Int,
) {
    val isRemoved: Boolean
        get() = name.isEmpty()

    fun read(): ByteArray = update.copyOfRange(start, start + size)
}

/**
 * The files of updates. The store build leads the app's calls of `painterResource`, `Font`,
 * `Res.readBytes` and the like through functions that ask here first.
 */
object UpdateResources {
    /**
     * Those of every update that ran in this process: after hot reload a picture of the last one
     * can still be on the screen. Null until an update brings a file.
     */
    @Volatile private var names: Map<String, ResourceFile>? = null

    /** Only those of the current update. */
    @Volatile private var paths = emptyMap<String, ResourceFile>()

    /** Without an update that has files this is all that an app pays. */
    val isEmpty: Boolean
        get() = names == null

    /** What an accessor of the update stands for. */
    fun named(name: String): ResourceFile? = names?.get(name)

    /** What `Res.readBytes` has to return instead of the file in the installed app. */
    fun at(path: String): ResourceFile? = paths[path]

    internal fun show(files: List<ResourceFile>) {
        paths = files.associateBy { it.path }
        val content = files.filter { !it.isRemoved }
        if (content.isNotEmpty()) names = names.orEmpty() + content.associateBy { it.name }
    }
}
