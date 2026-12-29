package at.quickme.overdub.gradle

import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationBuildType
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationVariant
import com.android.build.api.variant.BuiltArtifactsLoader
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.work.DisableCachingByDefault

/** Tells `overdub share` the server of the app, and the APK if it wants one. */
@DisableCachingByDefault(because = "writes two lines")
abstract class ShareApp : DefaultTask() {
    @get:Input abstract val server: Property<String>

    /** Why there is nothing to share. The task says it, so that all others go on. */
    @get:Input @get:Optional abstract val problem: Property<String>

    @get:InputFiles
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val apks: DirectoryProperty

    @get:Internal abstract val loader: Property<BuiltArtifactsLoader>

    @get:OutputFile abstract val answer: RegularFileProperty

    @TaskAction
    fun write() {
        problem.orNull?.let { throw GradleException("Overdub: $it") }
        val apk =
            apks.orNull?.let { folder ->
                val all = loader.get().load(folder)?.elements.orEmpty()
                all.singleOrNull()?.outputFile
                    ?: throw GradleException(
                        "Overdub: a track is one APK for all devices, but this build has made ${all.size}"
                    )
            }
        answer.get().asFile.writeText(listOfNotNull(server.get(), apk).joinToString("\n"))
    }
}

/** What `overdub share` asks for with `-Poverdub.share`. Without it, a build is as ever. */
internal enum class ShareMode {
    /** An APK for a track. The server signs it. */
    BUILD,
    /** Only the server, because the code comes from `overdub dev`. */
    LIVE,
}

internal val Project.shareMode: ShareMode?
    get() =
        providers.gradleProperty("overdub.share").orNull?.let { name ->
            ShareMode.entries.find { it.name.lowercase() == name }
                ?: throw GradleException("Overdub: overdub.share is \"build\" or \"live\"")
        }

/** R8 takes most of the time of a build, and somebody waits for the link. */
internal fun ApplicationExtension.buildQuickly(type: ApplicationBuildType) {
    // Either of them is enough to start it.
    type.isMinifyEnabled = false
    type.optimization.enable = false
    type.isShrinkResources = false
    // A build type without one takes that of its flavor.
    type.signingConfig = null
    defaultConfig.signingConfig = null
    productFlavors.forEach { it.signingConfig = null }
    splits.abi.isEnable = false
}

/** Collects the variants that can be shared, and offers one of them as `overdubShare`. */
internal class SharedVariant(
    private val project: Project,
    private val options: ApkExtension,
    private val mode: ShareMode,
) {
    private val variants = sortedMapOf<String, ApplicationVariant>()

    fun add(variant: ApplicationVariant) {
        variants[variant.name] = variant
    }

    fun register() {
        val answers = project.rootDir.resolve("build/overdub/share")
        project.tasks.register("overdubShare", ShareApp::class.java) {
            description = "Builds the app for overdub share."
            server.set(options.server)
            answer.set(answers.resolve(project.path.replace(':', '_') + ".txt"))
            val wanted = options.shareVariant.orNull
            val variant = if (wanted == null) variants.values.singleOrNull() else variants[wanted]
            if (variant == null) problem.set(problem(wanted))
            else if (mode == ShareMode.BUILD) {
                apks.set(variant.artifacts.get(SingleArtifact.APK))
                loader.set(variant.artifacts.getBuiltArtifactsLoader())
            }
        }
    }

    private fun problem(wanted: String?): String {
        val all = variants.keys.joinToString()
        return when {
            variants.isEmpty() ->
                "only a release build with a trackKey in overdubApk can be shared, see docs/tracks.md"
            wanted != null ->
                "there is no variant $wanted for shareVariant in overdubApk, only $all"
            else -> "set shareVariant in overdubApk to one of $all"
        }
    }
}
