package at.quickme.overdub.gradle

import java.io.File
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ComponentSelector
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentSelector
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.attributes.Usage
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

/**
 * The libraries that `commonMain` can use, also those that it only gets through `api` of another
 * module. All targets have to see them: for iOS and macOS, Kotlin also shows what another module
 * has with `implementation`.
 */
internal fun commonLibraries(project: Project): Provider<Set<String>> {
    val declared = project.provider {
        listOf("commonMainApi", "commonMainImplementation")
            .flatMap { project.configurations.findByName(it)?.allDependencies.orEmpty() }
            .map { if (it is ProjectDependency) it.path else "${it.group}:${it.name}" }
            .toSet()
    }
    return project
        .provider {
            project.extensions
                .findByType(KotlinMultiplatformExtension::class.java)
                ?.targets
                .orEmpty()
                .filter { it.platformType != KotlinPlatformType.common }
                .mapNotNull {
                    it.compilations.findByName(KotlinCompilation.MAIN_COMPILATION_NAME)
                }
                .map {
                    librariesBehind(project, it.compileDependencyConfigurationName, declared)
                }
        }
        .flatMap { all ->
            all.reduceOrNull { some, more -> some.zip(more) { a, b -> a intersect b } }
                ?: project.provider { emptySet() }
        }
}

/** What a configuration has because of the [declared] dependencies. */
private fun librariesBehind(
    project: Project,
    configuration: String,
    declared: Provider<Set<String>>,
): Provider<Set<String>> =
    project.configurations
        .named(configuration)
        .flatMap { it.incoming.resolutionResult.rootComponent }
        .zip(declared) { root, names ->
            root.dependencies
                .filterIsInstance<ResolvedDependencyResult>()
                .filter { nameOf(it.requested) in names }
                .flatMap { AppModules.allOf(it.selected) }
                .mapNotNull { (it.id as? ModuleComponentIdentifier)?.moduleIdentifier }
                .map { it.toString() }
                .toSet()
        }

private fun nameOf(wanted: ComponentSelector) =
    when (wanted) {
        is ProjectComponentSelector -> wanted.projectPath
        is ModuleComponentSelector -> "${wanted.group}:${wanted.module}"
        else -> wanted.displayName
    }

/** A module for Android offers its classes in many forms, so Gradle has to know which one. */
private fun artifactsOf(
    compilation: KotlinCompilation<*>,
    configuration: String,
    androidType: String? = ANDROID_CLASSES,
    filter: (ComponentIdentifier) -> Boolean = { true },
): Provider<Set<ResolvedArtifactResult>> =
    compilation.target.project.configurations.named(configuration).flatMap {
        it.incoming
            .artifactView {
                componentFilter(filter)
                if (
                    androidType != null && compilation.platformType == KotlinPlatformType.androidJvm
                )
                    attributes.attribute(ARTIFACT_TYPE_ATTRIBUTE, androidType)
            }
            .artifacts
            .resolvedArtifacts
    }

/** All that is in the app as it was compiled for the store: no modules with the plugin. */
internal fun librariesOf(compilation: KotlinCompilation<*>): Provider<List<Library>> {
    val isPart = AppModules(compilation.target.project).isPart
    val compiled =
        artifactsOf(compilation, compilation.compileDependencyConfigurationName) {
            !isPart(it)
        }
    // What another module uses with implementation need not be on our compile classpath.
    val runtime =
        compilation.runtimeDependencyConfigurationName
            ?: return compiled.zip(composeResourcesOf(compilation)) { all, files ->
                val (others, own) =
                    all.partition { it.id.componentIdentifier is ModuleComponentIdentifier }
                others.map(::packed) + own.map(::library) + files
            }
    // As they come from the repository. An AAR has more than classes.
    val packaged =
        artifactsOf(compilation, runtime, androidType = null) { it is ModuleComponentIdentifier }
    val libraries =
        if (compilation.platformType == KotlinPlatformType.jvm) {
            compiled.zip(packaged) { seen, shipped ->
                val jars = shipped.groupBy { it.id.componentIdentifier }
                val counts = seen.groupingBy { it.id.componentIdentifier }.eachCount()
                seen.map { artifact ->
                    val id = artifact.id.componentIdentifier
                    // A transformed artifact or a second classifier may have different bytes.
                    val both =
                        id is ModuleComponentIdentifier &&
                            counts[id] == 1 &&
                            artifact.file.extension == "jar" &&
                            jars[id]?.singleOrNull()?.file == artifact.file
                    if (both) Library(id.displayName, null, artifact.file) else library(artifact)
                }
            }
        } else compiled.map(::toLibraries)
    val contents =
        libraries.zip(packaged) { all, shipped ->
            val known = all.filter { it.input != null }.map { it.name }.toSet()
            val packed = shipped.map(::packed).filter { it.name !in known }
            val names = packed.map { it.name }.toSet()
            all.filter { it.name !in names } + packed
        }
    fun modules(type: String) =
        artifactsOf(compilation, runtime, type) {
            it !is ModuleComponentIdentifier && !isPart(it)
        }
    val modules =
        if (compilation.platformType != KotlinPlatformType.androidJvm)
            modules(ANDROID_CLASSES).map(::toLibraries)
        else
            ANDROID_FILES.fold(modules(ANDROID_CLASSES).map(::toLibraries)) { all, type ->
                all.zip(modules(type).map(::toLibraries)) { a, b ->
                    a + b.map { Library("$type of ${it.name}", it.file) }
                }
            }
    val versions =
        compilation.target.project.configurations.named(runtime).flatMap { configuration ->
            configuration.incoming.resolutionResult.rootComponent.map { root ->
                componentsOf(root).filterIsInstance<ModuleComponentIdentifier>().map {
                    Library(it.displayName, null)
                }
            }
        }
    return contents.zip(modules.zip(versions) { a, b -> a + b }) { all, hidden ->
        val names = all.map { it.name }.toSet()
        // Of modules both: two can have the same name, and one can offer several parts.
        (all + hidden.filter { it.file != null || it.name !in names }).distinctBy {
            it.name to it.input
        }
    }
}

/** For iOS and macOS: a KLIB has only code, so other modules offer these files on their own. */
private fun composeResourcesOf(compilation: KotlinCompilation<*>): Provider<List<Library>> {
    val project = compilation.target.project
    val isPart = AppModules(project).isPart
    val usage = project.objects.named(Usage::class.java, "kotlin-multiplatformresources")
    return project.configurations
        .named(compilation.compileDependencyConfigurationName)
        .flatMap {
            it.incoming
                .artifactView {
                    withVariantReselection()
                    componentFilter { id -> id is ProjectComponentIdentifier && !isPart(id) }
                    attributes.askFor(usage, like = it)
                }
                .artifacts
                .resolvedArtifacts
        }
        .map(::toLibraries)
        .map { all -> all.map { Library("composeResources of ${it.name}", it.file) } }
}

/**
 * For a view with other files of the same modules. Gradle forgets there what the configuration
 * asked for, and a module with several targets would give the files of any of them.
 */
internal fun AttributeContainer.askFor(usage: Usage, like: Configuration) {
    for (key in like.attributes.keySet()) copy(key, like.attributes)
    attribute(Usage.USAGE_ATTRIBUTE, usage)
}

internal fun <T : Any> AttributeContainer.copy(key: Attribute<T>, from: AttributeContainer) {
    from.getAttribute(key)?.let { attribute(key, it) }
}

private fun toLibraries(artifacts: Set<ResolvedArtifactResult>) = artifacts.map(::library)

private fun library(artifact: ResolvedArtifactResult): Library {
    val id = artifact.id.componentIdentifier
    return Library(nameOf(id), artifact.file.takeIf { id !is ModuleComponentIdentifier })
}

private fun packed(artifact: ResolvedArtifactResult) =
    Library(artifact.id.componentIdentifier.displayName, null, null, artifact.file)

/** Gradle calls a build that is included like its folder, which can have any name. */
private fun nameOf(id: ComponentIdentifier): String {
    if (id !is ProjectComponentIdentifier) return id.displayName
    val path = id.projectPath.takeIf { it != ":" } ?: ":${id.projectName}"
    return "project '$path'"
}

/** Libraries that the code is compiled against, but that are not in the finished app. */
internal fun compileOnly(kotlinCompilation: KotlinCompilation<*>): Provider<List<File>> {
    val project = kotlinCompilation.target.project
    val isPart = AppModules(project).isPart
    fun name(id: ComponentIdentifier) =
        when (id) {
            is ModuleComponentIdentifier -> id.moduleIdentifier.toString()
            else -> id.displayName
        }

    // Native targets have no runtime libraries of their own.
    val runtime =
        kotlinCompilation.runtimeDependencyConfigurationName
            ?: return project.provider { emptyList() }
    val components =
        project.configurations.named(runtime).flatMap {
            it.incoming.resolutionResult.rootComponent
        }
    // The graph of components does not have libraries that a build file adds with `files(…)`.
    val plain =
        artifactsOf(kotlinCompilation, runtime) {
            it !is ModuleComponentIdentifier && it !is ProjectComponentIdentifier
        }
    return artifactsOf(
            kotlinCompilation,
            kotlinCompilation.compileDependencyConfigurationName,
        ) {
            !isPart(it)
        }
        .zip(components) { artifacts, root ->
            val present = componentsOf(root).map(::name).toSet()
            artifacts.filter { name(it.id.componentIdentifier) !in present }.map { it.file }
        }
        .zip(plain) { files, present -> files - present.map { it.file }.toSet() }
}

/** Everything that ends up in the app. */
internal fun componentsOf(root: ResolvedComponentResult): Set<ComponentIdentifier> =
    AppModules.allOf(root).mapTo(HashSet()) { it.id }

private const val ANDROID_CLASSES = "android-classes-jar"
/** What else a module gives to an Android app. */
private val ANDROID_FILES =
    listOf("java-res", "res", "assets", "jni", "manifest", "consumer-proguard-rules").map {
        "android-$it"
    }
