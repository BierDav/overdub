package at.quickme.overdub.gradle

import com.android.build.api.variant.KotlinMultiplatformAndroidComponentsExtension
import com.android.build.api.variant.Sources
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinAndroidTarget

private const val MULTIPLATFORM = "org.jetbrains.kotlin.multiplatform"
private const val ANDROID_LIBRARY = "com.android.kotlin.multiplatform.library"
private val OTHER_CODE =
    listOf(
        "com.android.application",
        "com.android.library",
        "org.jetbrains.kotlin.android",
        "org.jetbrains.kotlin.jvm",
    )

/**
 * What this module puts into an Android app besides Kotlin code: resources, assets, native
 * libraries, manifests and Java code. Android knows the folders. The build file can name others
 * than `src/androidMain`, and tasks can generate some.
 */
internal fun androidFiles(project: Project): ConfigurableFileCollection {
    val files = project.objects.fileCollection()
    project.pluginManager.withPlugin(ANDROID_LIBRARY) {
        try {
            project.extensions
                .getByType(KotlinMultiplatformAndroidComponentsExtension::class.java)
                .onVariants {
                    files.addAll(project, it.sources)
                    // those that only the build file names
                    files.from(it.consumerProguardFiles)
                }
        } catch (e: NoClassDefFoundError) {
            throw GradleException(
                "Overdub does not see the Android plugin of ${project.path}. Declare it where Overdub " +
                    "is declared: put id(\"$ANDROID_LIBRARY\") version \"…\" apply false next to it",
                e,
            )
        }
    }
    return files
}

private fun ConfigurableFileCollection.addAll(project: Project, sources: Sources) {
    fun files(folders: Provider<*>) = project.files(folders).asFileTree
    // Those of Compose are among the assets, but an update can bring them.
    fun withoutCompose(folders: Provider<*>) =
        files(folders).matching { exclude("composeResources/**") }
    // null if this kind of file is not enabled in the module
    for (kind in listOfNotNull(sources.res, sources.shaders, sources.mlModels)) from(
        files(kind.all)
    )
    sources.assets?.let { from(withoutCompose(it.all)) }
    sources.resources?.let { from(withoutCompose(it.all)) }
    sources.java?.let { from(files(it.all).matching { include("**/*.java") }) }
    sources.keepRules?.let { from(files(it.all)) }
    from(sources.manifests.all)
    // Hot reload does not look at them, and to build them can take long.
    if (project.overdubMode.get() != OverdubMode.DEV) sources.jniLibs?.let { from(files(it.all)) }
}

/**
 * Overdub finds no code to update in another kind of module, and the app would never get an update.
 */
internal fun Project.requireMultiplatform() = afterEvaluate {
    if (overdubMode.get() == OverdubMode.OFF) return@afterEvaluate
    val android =
        "Apply $ANDROID_LIBRARY there, and keep the app for Android in a module without Overdub"
    if (!pluginManager.hasPlugin(MULTIPLATFORM)) {
        val problem =
            "Overdub cannot update the code of $path, because it is not a Kotlin Multiplatform module. " +
                "Move the code that updates should change into a module with the plugin $MULTIPLATFORM. " +
                "For Android: $android"
        // `subprojects { … }` also reaches folders that only have other modules in them
        if (OTHER_CODE.any(pluginManager::hasPlugin)) throw GradleException(problem)
        return@afterEvaluate logger.warn("w: $problem")
    }
    val targets =
        extensions.getByType(KotlinMultiplatformExtension::class.java).targets.filter {
            it.platformType != KotlinPlatformType.common
        }
    if (targets.any { it is KotlinAndroidTarget }) {
        val problem =
            "Overdub cannot update the code of $path for Android, because it uses androidTarget(). $android"
        if (targets.all { it is KotlinAndroidTarget }) throw GradleException(problem)
        logger.warn("w: $problem")
    }
}
