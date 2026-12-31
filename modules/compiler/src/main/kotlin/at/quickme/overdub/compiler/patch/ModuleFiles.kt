package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.KnownText
import at.quickme.overdub.compiler.parts.many
import at.quickme.overdub.compiler.parts.text
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * What the code of one module does with the files of Compose, in this module and in others. Only
 * the module that starts the app knows which files have changed in all of them.
 */
internal class FileUses {
    /**
     * Code that asks for the address of a file, with `Res.getUri`.
     *
     * @property root where the files of the module with this `Res` are
     */
    class Address(val path: KnownText, val root: String, val place: String) {
        fun leadsTo(file: String): Boolean {
            if (path.canBe(file)) return true
            // a page can have its pictures and styles anywhere, `../css/style.css`
            if (path.end.substringAfterLast('.', "").lowercase() in ALONE) return false
            return file.startsWith("${root}files/") ||
                file.startsWith(path.start.substring(0, path.start.lastIndexOf('/') + 1))
        }
    }

    /**
     * An image or a font in the hands of a function that reads it without asking the update.
     *
     * @property accessors which ones it can be, null if nobody can tell
     */
    class Gift(val type: String, val accessors: Set<String>?, val to: String, val place: String)

    val addresses = ArrayList<Address>()
    val gifts = ArrayList<Gift>()

    /**
     * Images whose type gets lost, for example in a `var` of the type `Any` or as an argument for
     * one, with their type and [Gift.accessors].
     */
    val lost = LinkedHashSet<Pair<String, Set<String>?>>()

    /**
     * Functions of libraries that get a value nobody knows, and where. It can be each of [lost], of
     * every module.
     */
    val unknown = LinkedHashSet<Pair<String, String>>()

    /** Where the module uses a `ResourceReader` itself. */
    var ownReader: String? = null

    private companion object {
        /**
         * Types of files that never point to other files. An SVG could, but whoever shows it as an
         * image does not load them: neither image libraries do, nor a browser for `<img>`.
         */
        val ALONE =
            ("aac aiff avif bin bmp caf csv db flac gif heic ico jpeg jpg json lottie m4a m4v mkv " +
                    "mov mp3 mp4 oga ogg ogv opus otf pdf png riv srt svg ttf txt vtt wav webm " +
                    "webp woff woff2 zip")
                .split(' ')
                .toSet()
    }
}

/**
 * The accessor of a new or changed file, such as `Res.drawable.icon`.
 *
 * @property paths where it finds its files, in the installed app or in the update
 */
internal class CarriedAccessor(val name: String, val type: String, val paths: List<String>)

/**
 * What a module tells the one that starts the app about the files of Compose.
 *
 * @property root where the finished app has its files, empty if it has none
 * @property accessors the names of all generated ones, as every module calls them
 * @property addressing its functions that only pass a path on to Compose, like `Res.getUri`
 * @property stale changed files that code without the plugin still shows as before
 * @property missing new files that such code does not find
 */
internal class ModuleFiles(
    val root: String,
    val accessors: Set<String>,
    val addressing: Set<String>,
    val carried: List<CarriedAccessor>,
    val stale: List<String>,
    val missing: List<String>,
    val uses: FileUses,
) {
    fun write(o: DataOutputStream) {
        fun texts(all: Collection<String>) = o.many(all) { o.text(it) }
        o.text(root)
        texts(accessors)
        texts(addressing)
        o.many(carried) {
            o.text(it.name)
            o.text(it.type)
            texts(it.paths)
        }
        texts(stale)
        texts(missing)
        o.many(uses.addresses) {
            texts(listOf(it.path.start, it.path.end, it.root, it.place))
            o.writeBoolean(it.path.isWhole)
        }
        o.many(uses.gifts) {
            texts(listOf(it.type, it.to, it.place))
            o.writeBoolean(it.accessors != null)
            texts(it.accessors.orEmpty())
        }
        o.many(uses.lost) { (type, accessors) ->
            o.text(type)
            o.writeBoolean(accessors != null)
            texts(accessors.orEmpty())
        }
        o.many(uses.unknown) { texts(it.toList()) }
        texts(listOfNotNull(uses.ownReader))
    }

    companion object {
        fun read(i: DataInputStream): ModuleFiles {
            fun texts() = i.many { i.text() }
            return ModuleFiles(
                i.text(),
                texts().toSet(),
                texts().toSet(),
                i.many { CarriedAccessor(i.text(), i.text(), texts()) },
                texts(),
                texts(),
                FileUses().apply {
                    addresses += i.many {
                        val (start, end, root, place) = texts()
                        FileUses.Address(KnownText(start, end, i.readBoolean()), root, place)
                    }
                    gifts += i.many {
                        val (type, to, place) = texts()
                        val isKnown = i.readBoolean()
                        val accessors = texts().toSet()
                        FileUses.Gift(type, accessors.takeIf { isKnown }, to, place)
                    }
                    lost += i.many {
                        val type = i.text()
                        val isKnown = i.readBoolean()
                        type to texts().toSet().takeIf { isKnown }
                    }
                    unknown += i.many { texts().let { (to, place) -> to to place } }
                    ownReader = texts().firstOrNull()
                },
            )
        }
    }
}
