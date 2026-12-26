package at.quickme.overdub.gradle

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property

/** `overdub { … }` in the build file of a module that updates can change. */
interface OverdubExtension {
    /** What the build produces, see [OverdubMode]. Also settable with `-Poverdub.mode=patch`. */
    val mode: Property<OverdubMode>

    /**
     * The version in the store: `overdubRelease` keeps it, and an update is made for it. Only the
     * module that starts the app has one. `-Poverdub.release=1.3.0` goes before it.
     */
    val release: Property<String>

    /** Holds what updates need of every release. Keep this directory in Git. */
    val releases: DirectoryProperty

    /**
     * More library API that updates may use: packages such as `kotlin.io`, or single classes and
     * functions such as `kotlin.io/println`. The store build already offers Compose, coroutines,
     * the core of the standard library and every library package that the app itself uses.
     */
    val api: ListProperty<String>

    /** Regular expression for files, classes and top-level names that always stay native. */
    val keep: Property<String>

    /** Puts the whole module into an update instead of only what changed. */
    val full: Property<Boolean>

    /** Bundle the inventory for on-device linking. Defaults to true for hot reload. */
    val universal: Property<Boolean>
}

enum class OverdubMode {
    /** A normal build without Overdub. */
    OFF,
    /** The normal build: an app that can take updates. */
    HOST,
    /** An update for the app that is in the store as [OverdubExtension.release]. */
    PATCH,
    /** An update for the last normal build on this machine, for hot reload with `overdub dev`. */
    DEV,
    /**
     * A normal build plus an update with every unchanged function, to compare interpreter and
     * native.
     */
    FORCE,
}
