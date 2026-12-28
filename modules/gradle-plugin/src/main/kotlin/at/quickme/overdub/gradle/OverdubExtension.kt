package at.quickme.overdub.gradle

import org.gradle.api.Project
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider

/** `overdub { … }` in the build file of a module that updates can change. */
interface OverdubExtension {
    /**
     * The version in the store: `overdubRelease` keeps it, and an update is made for it. Only the
     * module that starts the app has one. `-Poverdub.release=1.3.0` goes before it.
     */
    val release: Property<String>

    /** Desktop main class for the optional overdubScene<Target> development task. */
    val sceneMain: Property<String>

    /**
     * More library API that updates may use: packages such as `kotlin.io`, or single classes and
     * functions such as `kotlin.io/println`. The store build already offers Compose, coroutines,
     * the core of the standard library and every library package that the app itself uses.
     */
    val api: ListProperty<String>

    /** Regular expression for files, classes and top-level names that always stay native. */
    val keep: Property<String>

    /** Bundle the inventory for on-device linking. Defaults to true for hot reload. */
    val embedInventory: Property<Boolean>

    @Deprecated("Use embedInventory", ReplaceWith("embedInventory"))
    val universal: Property<Boolean>
        get() = embedInventory
}

/** These control one Gradle invocation across all modules. */
internal val Project.overdubMode: Provider<OverdubMode>
    get() =
        providers
            .gradleProperty("overdub.mode")
            .map { OverdubMode.valueOf(it.uppercase()) }
            .orElse(OverdubMode.HOST)

internal val Project.keptReleases
    get() = layout.projectDirectory.dir("overdub")

internal enum class OverdubMode {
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
