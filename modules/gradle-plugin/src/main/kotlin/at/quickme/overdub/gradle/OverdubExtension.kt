package at.quickme.overdub.gradle

import org.gradle.api.Project
import org.gradle.api.file.RegularFile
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

    /**
     * The public keys that `overdub keygen` printed: first the one that signs every update, then
     * the one from the safe. An update signed with a later key ends all keys before it. They are a
     * part of the store build and stay the same for it, so check them before you ship. Only for the
     * module that starts the app.
     */
    val publicKeys: ListProperty<String>

    /**
     * Where the app asks for updates: the folder of `overdub publish` on a web server, or an app of
     * a deployment server. No update can change it for the start of the app, so use a domain that
     * you will keep. Can also be passed to `OverdubApp.start`.
     */
    val server: Property<String>

    /** Desktop main class for the optional overdubScene<Target> development task. */
    val sceneMain: Property<String>

    /**
     * More library API that updates may use: packages such as `kotlin.io`, or single classes and
     * functions such as `kotlin.io/println`. The store build already offers Compose, coroutines,
     * the core of the standard library and every library package that the app itself uses.
     */
    val api: ListProperty<String>

    /**
     * Regular expression for what always stays native, for example because it has to be fast: the
     * name of a file such as `Audio.kt`, the full name of a class or the name of a top-level
     * declaration. An update that changes it is refused.
     */
    val keep: Property<String>

    /** Bundle the inventory for on-device linking. Defaults to true for hot reload. */
    val embedInventory: Property<Boolean>
}

/**
 * These control one Gradle invocation across all modules. Those of an included build are libraries
 * for the app, which an update cannot change, so they have to look like in the store build.
 */
internal val Project.overdubMode: Provider<OverdubMode>
    get() {
        val mode =
            providers
                .gradleProperty("overdub.mode")
                .map { OverdubMode.valueOf(it.uppercase()) }
                .orElse(OverdubMode.HOST)
        if (gradle.parent == null) return mode
        // It can also be an app of its own, in a build that only puts several projects together.
        val release = extensions.getByType(OverdubExtension::class.java).release
        return mode.map { if (it == OverdubMode.OFF || release.isPresent) it else OverdubMode.HOST }
    }

/** The kept release that a running app was built as, if hot reload has no build of its own. */
internal val Project.devRelease: String?
    get() =
        if (overdubMode.get() != OverdubMode.DEV) null
        else providers.gradleProperty("overdub.dev.release").orNull

/** Whether the source is compared with a kept release and not with the last normal build here. */
internal val Project.isForRelease
    get() = overdubMode.get() == OverdubMode.PATCH || devRelease != null

internal val Project.keptReleases
    get() = layout.projectDirectory.dir("overdub")

/**
 * The version of Overdub that has built the release, if that is another one than ours. The runtime
 * in the app is of that version. In a normal build it also selects the compiler plugin.
 */
internal val Project.releaseBuiltWith: String?
    get() = providers.gradleProperty("overdub.built").orNull

/** What `overdub update` needs from a normal build that nobody installs, see ADR 0024. */
internal val Project.describe: Describe?
    get() =
        if (overdubMode.get() != OverdubMode.HOST) null
        else
            providers.gradleProperty("overdub.describe").orNull?.let {
                Describe.valueOf(it.uppercase())
            }

/** Which compiler plugin says what is in the new source. */
internal enum class Describe {
    /** The one that has built the release. */
    RELEASE,
    /** The one of this version. */
    THIS;

    val folder
        get() = "describe-" + name.lowercase()
}

/**
 * What an update is compared with. For a release that is the kept one, for everything else the last
 * normal build on this machine. Hot reload can do either.
 *
 * @param modules for a module that does not start the app: that one has the files of all
 */
internal class InstalledFiles(
    private val project: Project,
    private val release: Provider<String>,
    private val target: String,
    private val modules: AppModules?,
) {
    fun file(kind: String): Provider<RegularFile> {
        val build = project.layout.buildDirectory
        val description = project.describe
        return when {
            description != null -> build.file("overdub/${description.folder}/$target.$kind")
            !project.isForRelease -> build.file("overdub/installed/$target.$kind")
            modules != null -> modules.installed(target)
            else -> project.keptReleases.file(release.map { "$it/$target.$kind" })
        }
    }
}

internal enum class OverdubMode {
    /** A normal build without Overdub. */
    OFF,
    /** The normal build: an app that can take updates. */
    HOST,
    /** An update for the app that is in the store as [OverdubExtension.release]. */
    PATCH,
    /**
     * An update for hot reload with `overdub dev`: for the last normal build on this machine, or
     * for the kept release that `-Poverdub.dev.release` names.
     */
    DEV,
    /**
     * A normal build plus an update with every unchanged function, to compare interpreter and
     * native.
     */
    FORCE,
}
