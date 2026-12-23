package at.quickme.overdub.gradle

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property

/** `overdub { … }` in the build file of the module that holds the app's code. */
interface OverdubExtension {
    /** What the build produces, see [OverdubMode]. Also settable with `-Poverdub.mode=patch`. */
    val mode: Property<OverdubMode>

    /** Version of the store release that is built, or that a patch is made for. */
    val release: Property<String>

    /**
     * Holds one manifest per release and target. Patches need them, so keep this directory in Git.
     */
    val manifests: DirectoryProperty

    /**
     * Library API that patches may use. The default covers Compose, coroutines and serialization.
     */
    val surface: RegularFileProperty

    /** Regular expression for files, classes and top-level names that always stay native. */
    val keep: Property<String>

    /** Puts the whole module into a patch instead of only what changed. */
    val full: Property<Boolean>
}

enum class OverdubMode {
    /** A normal build without Overdub. */
    OFF,
    /** The store build. It writes the manifest. */
    HOST,
    /** Compares the sources with the manifest of [OverdubExtension.release] and writes a patch. */
    PATCH,
    /**
     * A store build plus a patch with every unchanged function, to compare interpreter and native.
     */
    FORCE,
}
