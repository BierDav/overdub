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
@OverdubCompilerApi
class ResourceFile
internal constructor(
    val path: String,
    val name: String,
    /** Whether the system reads it only from the disk, as Android does with a font. */
    val needsDisk: Boolean,
    private val update: ByteArray,
    private val start: Int,
    val size: Int,
) {
    /** Where [Updates] has put it, if it [needsDisk]. */
    @Volatile
    var place: String? = null
        internal set

    val isRemoved: Boolean
        get() = name.isEmpty()

    fun read(): ByteArray = update.copyOfRange(start, start + size)

    internal fun isSame(content: ByteArray): Boolean =
        content.size == size && content.indices.all { content[it] == update[start + it] }
}

/**
 * The files of updates. The store build leads the app's calls of `painterResource`, `Font`,
 * `Res.readBytes` and the like through functions that ask here first.
 */
@OverdubCompilerApi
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

    /** What an update has under a name of its own. */
    fun named(name: String): ResourceFile? = names?.get(name)

    /**
     * What to show instead of the file at this path. The accessor of a new image has the name as
     * its path, the one of a changed image the path in the installed app.
     */
    fun find(path: String): ResourceFile? = named(path) ?: at(path)?.takeIf { !it.isRemoved }

    /** What `Res.readBytes` has to return instead of the file in the installed app. */
    fun at(path: String): ResourceFile? = paths[path]

    internal fun show(files: List<ResourceFile>) {
        paths = files.associateBy { it.path }
        val content = files.filter { !it.isRemoved }
        if (content.isNotEmpty()) names = names.orEmpty() + content.associateBy { it.name }
    }
}
