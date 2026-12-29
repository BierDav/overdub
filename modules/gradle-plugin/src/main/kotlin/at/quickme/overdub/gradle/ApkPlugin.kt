package at.quickme.overdub.gradle

import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.SetProperty

/** On the Android application module. Only the [buildTypes] receive these inputs. */
interface ApkExtension {
    /** `debug` by default. A release build type also needs [trackKey]. */
    val buildTypes: SetProperty<String>
    val channel: Property<String>
    val publicKey: Property<String>
    val server: Property<String>
    val automatic: Property<Boolean>
    val shizuku: Property<Boolean>

    /**
     * The public key of the server for tracks of branches, from `overdub track setup`. With it, a
     * release build can switch between Main and the builds of branches, see docs/tracks.md.
     */
    val trackKey: Property<String>

    /**
     * The files that change the database, so that nobody returns to a build that cannot read it.
     * Only files that never change again, because Main would not start with another content.
     */
    val migrations: ConfigurableFileCollection

    /**
     * The same for data without such files, such as that of a library: a name, and a version that
     * only goes up.
     */
    val dataVersions: MapProperty<String, Long>

    /** What `overdub share` builds, such as `freeRelease`. Needed only if there are several. */
    val shareVariant: Property<String>
}

/** Iroh and JNA bring their libraries for computers along. */
private val DESKTOP = listOf("darwin-*/**", "linux-*/**", "win32-*/**")

/** `ApkRelease` takes 18 digits. */
private const val MAX_VERSION = 999_999_999_999_999_999

class ApkPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val options = target.extensions.create("overdubApk", ApkExtension::class.java)
        options.buildTypes.convention(setOf("debug"))
        options.automatic.convention(false)
        options.shizuku.convention(false)
        target.pluginManager.withPlugin("com.android.application") {
            val components =
                target.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
            val mode = target.shareMode
            val shared = mode?.let { SharedVariant(target, options, it) }
            shared?.register()
            components.finalizeDsl { android ->
                for (name in options.buildTypes.get()) {
                    val type = android.buildTypes.getByName(name)
                    val artifact =
                        if (options.shizuku.get()) "overdub-dev-shizuku" else "overdub-dev-android"
                    target.dependencies.add(
                        "${name}Implementation",
                        "at.quickme.overdub:$artifact:${OverdubPlugin.VERSION}",
                    )
                    type.manifestPlaceholders.putAll(
                        options.placeholders(name, isRelease = !type.isDebuggable)
                    )
                    if (mode == ShareMode.BUILD && !type.isDebuggable) android.buildQuickly(type)
                }
            }
            components.onVariants { variant ->
                if (variant.buildType !in options.buildTypes.get()) return@onVariants
                variant.packaging.resources.excludes.addAll(DESKTOP)
                if (!variant.debuggable) {
                    refuseBundle(target, variant.name)
                    shared?.add(variant)
                }
            }
        }
    }

    /** Google Play does not allow apps that install themselves from elsewhere. */
    private fun refuseBundle(target: Project, variant: String) {
        val bundle = "build${variant.replaceFirstChar(Char::uppercase)}PreBundle"
        target.tasks
            .matching { it.name == bundle }
            .configureEach {
                doFirst {
                    error(
                        "$variant installs its own updates. Leave it out of overdubApk for Google Play"
                    )
                }
            }
    }

    private fun ApkExtension.placeholders(
        type: String,
        isRelease: Boolean,
    ): Map<String, String> {
        val url = URI(server.get())
        require(
            server.get().matches(Regex("overdub://dev/[a-f0-9]{64}")) ||
                (url.scheme == "https" &&
                    url.host != null &&
                    url.fragment == null &&
                    url.userInfo == null &&
                    url.query == null)
        ) {
            "Use HTTPS or a trusted overdub://dev/ link for APK updates"
        }
        checkKey(publicKey.get(), "the public key from overdub keygen")
        val channel = channel.getOrElse(if (isRelease) "main" else "development")
        if (isRelease) {
            require(trackKey.isPresent) { "The release build type $type needs a trackKey" }
            checkKey(trackKey.get(), "the publicKey from overdub track setup as trackKey")
            require(trackKey.get() != publicKey.get()) {
                "trackKey has to be another one than publicKey, or a branch could replace Main"
            }
            require(!shizuku.get()) { "Shizuku would give its rights to every branch" }
            require(channel == "main") { "Release builds with tracks start on the channel main" }
            require(url.scheme == "https") { "Tracks need a deployment server" }
        }
        require(channel.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,62}"))) {
            "Invalid APK channel"
        }
        val mode =
            when {
                shizuku.get() -> "SHIZUKU"
                automatic.get() -> "AUTOMATIC"
                else -> "ASK"
            }
        return mapOf(
            "overdubApkChannel" to channel,
            "overdubApkServer" to server.get(),
            "overdubApkKey" to publicKey.get(),
            "overdubApkMode" to mode,
            "overdubApkTracks" to isRelease.toString(),
            "overdubApkTrackKey" to if (isRelease) trackKey.get() else "",
            "overdubApkMigrations" to if (isRelease) known() else "",
            // without tracks nothing takes a link, but the manifest needs a value
            "overdubApkHost" to if (isRelease) url.host else "overdub.invalid",
            "overdubApkPath" to if (isRelease) url.path.trimEnd('/') else "",
        )
    }

    private fun checkKey(key: String, what: String) {
        val point = Base64.getDecoder().decode(key)
        require(point.size == 65 && point.first() == 4.toByte()) { "Use $what" }
    }

    private fun ApkExtension.known(): String {
        val versions =
            dataVersions.get().map { (name, version) ->
                require(name.matches(Regex("[a-z][a-z0-9-]{0,39}")) && version in 0..MAX_VERSION) {
                    "\"$name\" cannot be in dataVersions with $version"
                }
                "$name=$version"
            }
        return (hashes() + versions).sorted().joinToString(",")
    }

    /** Of their content: a moved file is still the same migration. */
    private fun ApkExtension.hashes(): List<String> =
        migrations.files
            .map { file ->
                MessageDigest.getInstance("SHA-256").digest(file.readBytes()).take(8).joinToString(
                    ""
                ) {
                    "%02x".format(it)
                }
            }
            .distinct()
}
