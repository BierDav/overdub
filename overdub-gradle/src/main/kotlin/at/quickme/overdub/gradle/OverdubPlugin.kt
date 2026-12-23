package at.quickme.overdub.gradle

import java.io.File
import org.gradle.api.Project
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

/** Adds runtime, generated sources and compiler plugin to a Kotlin Multiplatform module. */
class OverdubPlugin : KotlinCompilerPluginSupportPlugin {
    override fun apply(target: Project) {
        val overdub = target.extensions.create("overdub", OverdubExtension::class.java)
        overdub.mode.convention(
            target.providers
                .gradleProperty("overdub.mode")
                .map { OverdubMode.valueOf(it.uppercase()) }
                .orElse(OverdubMode.HOST)
        )
        overdub.release.convention(target.providers.provider { target.version.toString() })
        overdub.manifests.convention(target.layout.projectDirectory.dir("overdub"))
        overdub.full.convention(
            target.providers.gradleProperty("overdub.full").map(String::toBoolean).orElse(false)
        )

        val surface = target.layout.buildDirectory.file("overdub/surface.txt")
        target.tasks.register("writeOverdubSurface", WriteOverdubSurface::class.java) {
            version.set(VERSION)
            output.set(surface)
        }
        // Only the path: some builds read compiler arguments before any task has run.
        overdub.surface.convention(surface)

        val sources =
            target.tasks.register("generateOverdubSources", GenerateOverdubSources::class.java) {
                version.set(VERSION)
                templates.set(target.provider { templatesFor(target) })
                output.set(target.layout.buildDirectory.dir("generated/overdub/commonMain/kotlin"))
            }
        target.plugins.withId("org.jetbrains.kotlin.multiplatform") {
            target.extensions.getByType(KotlinMultiplatformExtension::class.java).sourceSets.named(
                "commonMain"
            ) {
                kotlin.srcDir(sources)
                dependencies { implementation("$GROUP:overdub-runtime:$VERSION") }
            }
        }
    }

    private fun templatesFor(project: Project) = buildList {
        add("Stdlib.kt")
        if (project.plugins.hasPlugin("org.jetbrains.kotlin.plugin.compose")) add("Compose.kt")
        if (project.plugins.hasPlugin("org.jetbrains.kotlin.plugin.serialization"))
            add("Serialization.kt")
        if (usesComposeResources(project)) add("Resources.kt")
    }

    private fun usesComposeResources(project: Project) =
        listOf("commonMainApi", "commonMainImplementation").any { name ->
            project.configurations.findByName(name)?.dependencies.orEmpty().any {
                it.group == "org.jetbrains.compose.components" && it.name == "components-resources"
            }
        }

    override fun getCompilerPluginId() = GROUP

    override fun getPluginArtifact() = SubpluginArtifact(GROUP, "overdub-compiler", VERSION)

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        val overdub =
            kotlinCompilation.target.project.extensions.getByType(OverdubExtension::class.java)
        return kotlinCompilation.name == KotlinCompilation.MAIN_COMPILATION_NAME &&
            kotlinCompilation.platformType != KotlinPlatformType.common &&
            overdub.mode.get() != OverdubMode.OFF
    }

    override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<List<SubpluginOption>> {
        val target = kotlinCompilation.target
        val project = target.project
        val overdub = project.extensions.getByType(OverdubExtension::class.java)
        val mode = overdub.mode.get()
        val manifest = overdub.manifests.file(overdub.release.map { "$it/${target.name}.manifest" })
        val output = project.layout.buildDirectory.dir("overdub/${target.name}")
        val patch = output.map { it.file("patch.bin") }
        val report = output.map { it.file("report.txt") }
        val resources =
            project.layout.buildDirectory.dir(
                "generated/compose/resourceGenerator/preparedResources"
            )
        val libraryList =
            overdub.manifests.file(overdub.release.map { "$it/${target.name}.libraries" })
        val libraries =
            project.configurations
                .named(kotlinCompilation.compileDependencyConfigurationName)
                .flatMap { it.incoming.artifacts.resolvedArtifacts }
                .map { set ->
                    set.map { it.id.componentIdentifier.displayName }.toSortedSet().toList()
                }

        fun name(library: ResolvedArtifactResult) =
            when (val id = library.id.componentIdentifier) {
                is ModuleComponentIdentifier -> id.moduleIdentifier.toString()
                else -> id.displayName
            }
        // not in `output`, which the compile task empties before it starts
        val absentPackages = project.layout.buildDirectory.file("overdub/absent/${target.name}.txt")
        val runtime =
            kotlinCompilation.runtimeDependencyConfigurationName?.let {
                project.configurations.named(it)
            }
        // Native targets have no runtime libraries of their own.
        val compileOnly: Provider<List<File>> =
            if (runtime == null) project.provider { emptyList() }
            else
                project.configurations
                    .named(kotlinCompilation.compileDependencyConfigurationName)
                    .flatMap { it.incoming.artifacts.resolvedArtifacts }
                    .zip(runtime.flatMap { it.incoming.resolutionResult.rootComponent }) {
                        artifacts,
                        root ->
                        val present = componentsOf(root)
                        artifacts.filter { name(it) !in present }.map { it.file }
                    }
                    // the graph of components does not have libraries that are plain files
                    .zip(runtime.flatMap(::plainFiles)) { files, present -> files - present }

        kotlinCompilation.compileTaskProvider.configure {
            doFirst(WriteCompileOnlyPackages(absentPackages, compileOnly))
            dependsOn(project.tasks.named("writeOverdubSurface"))
            inputs.property("overdub.version", VERSION)
            inputs.file(overdub.surface).withPropertyName("overdub.surface")
            if (mode == OverdubMode.PATCH)
                inputs.file(manifest).withPropertyName("overdub.manifest")
            else outputs.file(manifest).withPropertyName("overdub.manifest")
            inputs.property("overdub.libraries", libraries)
            if (mode == OverdubMode.PATCH) {
                inputs.file(libraryList).withPropertyName("overdub.libraryList")
                doFirst(CompareLibraries(libraryList, libraries))
            } else {
                outputs.file(libraryList).withPropertyName("overdub.libraryList")
                doLast(WriteLibraries(libraryList, libraries))
            }
            if (mode != OverdubMode.HOST) outputs.dir(output).withPropertyName("overdub.output")
            // Overdub compares the whole module, so it has to see all of it in every build.
            if (this is KotlinCompile) incremental = false
            compilerOptions.freeCompilerArgs.addAll(
                "-Xcompiler-plugin-order=$SURFACE_ID>$COMPOSE_ID",
                "-Xcompiler-plugin-order=$COMPOSE_ID>$GROUP",
                "-P",
                "plugin:$SURFACE_ID:host=${GenerateOverdubSources.HOST_NAME}",
            )
            compilerOptions.freeCompilerArgs.addAll(
                absentPackages.map {
                    listOf(SURFACE_ID, GROUP).flatMap { id ->
                        listOf("-P", "plugin:$id:absent=${it.asFile.path}")
                    }
                }
            )
            compilerOptions.freeCompilerArgs.addAll(
                overdub.surface.map { listOf("-P", "plugin:$SURFACE_ID:surface=${it.asFile.path}") }
            )
        }

        return project.provider {
            buildList {
                add(SubpluginOption("mode", mode.name.lowercase()))
                add(SubpluginOption("host", GenerateOverdubSources.HOST_NAME))
                add(SubpluginOption("manifest", manifest.get().asFile.path))
                overdub.keep.orNull?.let { add(SubpluginOption("keep", it)) }
                if (mode != OverdubMode.HOST) add(SubpluginOption("out", patch.get().asFile.path))
                if (mode == OverdubMode.PATCH) {
                    add(SubpluginOption("label", overdub.release.get()))
                    add(SubpluginOption("report", report.get().asFile.path))
                    if (overdub.full.get()) add(SubpluginOption("full", "1"))
                    // The accessors contain a hash of every text, so they are the task's input.
                    add(SubpluginOption("resources", resources.get().asFile.path))
                }
            }
        }
    }

    /** Libraries that a build file adds with `files(…)`. */
    private fun plainFiles(configuration: Configuration): Provider<Set<File>> =
        configuration.incoming
            .artifactView {
                componentFilter {
                    it !is ModuleComponentIdentifier && it !is ProjectComponentIdentifier
                }
            }
            .artifacts
            .resolvedArtifacts
            .map { artifacts -> artifacts.mapTo(HashSet()) { it.file } }

    /** Every library that ends up in the app, without versions. */
    private fun componentsOf(root: ResolvedComponentResult): Set<String> {
        val names = HashSet<String>()
        val seen = HashSet<ResolvedComponentResult>()
        val open = ArrayDeque(listOf(root))
        while (open.isNotEmpty()) {
            val component = open.removeFirst()
            if (!seen.add(component)) continue
            names +=
                when (val id = component.id) {
                    is ModuleComponentIdentifier -> id.moduleIdentifier.toString()
                    else -> id.displayName
                }
            component.dependencies.filterIsInstance<ResolvedDependencyResult>().mapTo(open) {
                it.selected
            }
        }
        return names
    }

    internal companion object {
        const val GROUP = "at.quickme.overdub"
        const val SURFACE_ID = "at.quickme.overdub.surface"
        const val COMPOSE_ID = "androidx.compose.compiler.plugins.kotlin"
        val VERSION: String by lazy {
            GenerateOverdubSources.resource("overdub-version.txt").trim()
        }
    }
}
