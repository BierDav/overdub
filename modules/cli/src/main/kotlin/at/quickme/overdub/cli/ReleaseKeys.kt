package at.quickme.overdub.cli

import at.quickme.overdub.PatchError
import at.quickme.overdub.SignedUpdate
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.io.File
import java.math.BigInteger
import java.nio.file.Path

/**
 * The public keys that the apps in the store were built with. `overdubRelease` keeps them next to
 * the manifests. An app says nothing if it refuses an update, so a wrong key has to be found here.
 */
internal class ReleaseKeys(private val project: File) {
    /** @property family for previews, which have keys of their own */
    private class Kept(
        val folder: File,
        val build: String,
        val family: String,
        val keys: List<String>,
    ) {
        val release: String
            get() = folder.name

        /** Without `-beta.1` and the like, which says too little about what came first. */
        val version =
            NUMBER.findAll(release.substringBefore('-').substringBefore('+')).toList().map {
                it.value.toBigInteger()
            }
    }

    private val releases by lazy {
        manifestsIn(project)
            .filter { it.parentFile.parentFile?.name == "overdub" }
            .mapNotNull { manifest ->
                val keys = File(manifest.parentFile, "keys").takeIf { it.isFile }
                val target = manifest.manifestTarget()
                val trusted = keys?.readLines().orEmpty().filter { it.isNotBlank() }
                // Without any, the app may get them at its start.
                if (trusted.isEmpty() || target == null) null
                else Kept(manifest.parentFile, target.first, target.second, trusted)
            }
            .toList()
    }

    /** The keys that apps of these [builds] trust. */
    fun trustedBy(builds: List<String>): Set<String> =
        releases.filter { it.build in builds }.flatMap { it.keys }.toSet()

    /** The keys of every kept release, in its order. */
    val trusted: List<List<String>>
        get() = releases.map { it.keys }.distinct()

    /** One entry per release even when there are manifests for several platforms. */
    val recorded: Map<File, List<String>>
        get() = releases.associate { it.folder to it.keys }

    /** The keys of the release with the highest version, or of each that could be it, per app. */
    val newest: Map<File, List<String>>
        get() =
            releases
                .groupBy { it.folder.parentFile }
                .values
                .flatMap { app ->
                    val highest = app.map { it.version }.maxWith(::compareVersions)
                    app.filter { compareVersions(it.version, highest) == 0 || it.version.isEmpty() }
                }
                .associate { it.folder to it.keys }

    fun knows(build: String): Boolean = releases.any { it.build == build }

    /**
     * Stops if an app of the [build] would refuse what [key] signs.
     *
     * @param current what the apps get now, if that is known
     * @param retire the user knows that a later key ends all before it
     * @return what the user should know
     */
    fun check(build: String, key: SigningKey, current: SignedUpdate?, retire: Boolean): String? {
        val kept = releases.filter { it.build == build }
        // `overdub withdraw` also takes a preview back
        if (kept.isEmpty())
            return checkPreview(build, key, retire)
                ?: ("The keys of build $build are not known here, so nobody has checked this one. " +
                    "`overdub release` keeps them if publicKeys is in the build file.")
        for (app in kept) {
            val place = key.placeIn(app.keys)
            if (place < 0)
                fail(
                    "release ${app.release} does not trust this key, so its apps would refuse the update"
                )
            val last = current?.let { signerOf(it, app.keys) } ?: 0
            if (place < last)
                fail(
                    "the apps of release ${app.release} already have an update of a later key, so " +
                        "they do not take this one any more"
                )
            if (place > last && !retire)
                fail(
                    "this is key ${place + 1} of release ${app.release}. Apps that take an update " +
                        "of it never take one of an earlier key again, and nobody can undo that. If " +
                        "the earlier key is lost or stolen, add --retire-earlier-keys"
                )
        }
        return null
    }

    /**
     * The [current] update if the next one of [key] has to have a higher number. Apps compare the
     * keys first, so the number of another key says nothing, and a thief may have signed the
     * highest one there is.
     */
    fun lastOf(build: String, key: SigningKey, current: SignedUpdate?): SignedUpdate? {
        val kept = releases.filter { it.build == build }
        if (current == null || kept.isEmpty()) return current
        return current.takeIf {
            kept.any { app -> (signerOf(it, app.keys) ?: -1) == key.placeIn(app.keys) }
        }
    }

    /**
     * The same for a preview. Apps in the store could load one for their [family], so it should
     * have a key of its own.
     */
    fun checkPreview(family: String, key: SigningKey, retire: Boolean): String? {
        val kept = releases.filter {
            family in listOf(it.build, it.family) && key.placeIn(it.keys) >= 0
        }
        if (kept.isEmpty()) return null
        kept
            .find { key.placeIn(it.keys) > 0 }
            ?.let { app ->
                if (!retire)
                    fail(
                        "this is key ${key.placeIn(app.keys) + 1} of release ${app.release}. Its " +
                            "apps could take this preview, and then never take an update of an " +
                            "earlier key again. Use a key of its own for previews, or add " +
                            "--retire-earlier-keys"
                    )
            }
        return "Apps in the store trust this key, too. Whoever controls the web server could " +
            "give them this preview. Use a key of its own for previews."
    }

    private fun signerOf(update: SignedUpdate, keys: List<String>): Int? =
        try {
            update.signerIn(keys).takeIf { it >= 0 }
        } catch (_: PatchError) {
            null
        }

    private fun compareVersions(a: List<BigInteger>, b: List<BigInteger>): Int {
        for (i in 0 until maxOf(a.size, b.size)) {
            val order = (a.getOrNull(i) ?: ZERO).compareTo(b.getOrNull(i) ?: ZERO)
            if (order != 0) return order
        }
        return 0
    }

    private fun fail(text: String): Nothing = throw PrintMessage(text, 1, true)

    private companion object {
        val NUMBER = Regex("[0-9]+")
        val ZERO: BigInteger = BigInteger.ZERO
    }
}

/** For commands that sign. */
internal abstract class SigningCommand(name: String) : CliktCommand(name = name) {
    protected val project: Path by
        option(help = "folder of the Gradle project, which knows the keys of every release")
            .path(mustExist = true, canBeFile = false)
            .default(Path.of("."))
    protected val retire: Boolean by
        option(
                "--retire-earlier-keys",
                help = "for a backup key: apps that take this never trust an earlier key again",
            )
            .flag()
    protected val keys by lazy { ReleaseKeys(project.toFile().canonicalFile) }
}
