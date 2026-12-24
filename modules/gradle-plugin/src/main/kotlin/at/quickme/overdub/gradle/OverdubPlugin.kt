package at.quickme.overdub.gradle

import java.io.File
import java.io.File.pathSeparator
import java.util.concurrent.Callable
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitivity
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.SubpluginArtifact
import org.jetbrains.kotlin.gradle.plugin.SubpluginOption
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.gradle.tasks.KotlinCompileTool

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
        overdub.releases.convention(target.layout.projectDirectory.dir("overdub"))
        overdub.full.convention(
            target.providers.gradleProperty("overdub.full").map(String::toBoolean).orElse(false)
        )

        target.tasks.register("overdubRelease") {
            group = "overdub"
            description = "Keeps what updates of this store build need, for all targets."
        }
        target.tasks.register("overdubUpdate") {
            group = "overdub"
            description = "Builds the updates of a release for all targets that it has."
            doFirst(
                RequireRelease(
                    overdub.mode,
                    overdub.releases.dir(releaseOf(target, overdub)),
                    target.layout.buildDirectory.dir("overdub/patch"),
                )
            )
        }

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

    /** `-Poverdub.release=1.3.0` goes before the build file, for updates of older versions. */
    private fun releaseOf(project: Project, overdub: OverdubExtension): Provider<String> =
        project.providers.gradleProperty("overdub.release").orElse(overdub.release)

    private fun templatesFor(project: Project) = buildList {
        add("Stdlib.kt")
        if (project.plugins.hasPlugin("org.jetbrains.kotlin.plugin.compose")) add("Compose.kt")
        if (project.plugins.hasPlugin("org.jetbrains.kotlin.plugin.serialization"))
            add("Serialization.kt")
        if (usesComposeResources(project)) {
            add("Resources.kt")
            add("ResourceFiles.kt")
        }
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

    /** A module for Android offers its classes in many forms, so Gradle has to know which one. */
    private fun artifactsOf(
        compilation: KotlinCompilation<*>,
        configuration: String,
        androidType: String = ANDROID_CLASSES,
        filter: (ComponentIdentifier) -> Boolean = { true },
    ): Provider<Set<ResolvedArtifactResult>> =
        compilation.target.project.configurations.named(configuration).flatMap {
            it.incoming
                .artifactView {
                    componentFilter(filter)
                    if (compilation.platformType == KotlinPlatformType.androidJvm)
                        attributes.attribute(ARTIFACT_TYPE_ATTRIBUTE, androidType)
                }
                .artifacts
                .resolvedArtifacts
        }

    private fun librariesOf(compilation: KotlinCompilation<*>): Provider<List<Library>> {
        val libraries =
            artifactsOf(compilation, compilation.compileDependencyConfigurationName)
                .map(::toLibraries)
        // What another module uses with `implementation` is not there while this one is compiled.
        val runtime =
            compilation.runtimeDependencyConfigurationName
                ?: return libraries.zip(composeResourcesOf(compilation)) { a, b -> a + b }
        fun modules(type: String) =
            artifactsOf(compilation, runtime, type) { it !is ModuleComponentIdentifier }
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
        return libraries.zip(modules.zip(versions) { a, b -> a + b }) { all, hidden ->
            val names = all.map { it.name }.toSet()
            // Of modules both: two can have the same name, and one can offer several parts.
            (all + hidden.filter { it.file != null || it.name !in names }).distinctBy {
                it.name to it.file
            }
        }
    }

    /** For iOS and macOS: a KLIB has only code, so other modules offer these files on their own. */
    private fun composeResourcesOf(compilation: KotlinCompilation<*>): Provider<List<Library>> {
        val project = compilation.target.project
        val usage = project.objects.named(Usage::class.java, "kotlin-multiplatformresources")
        return project.configurations
            .named(compilation.compileDependencyConfigurationName)
            .flatMap {
                it.incoming
                    .artifactView {
                        withVariantReselection()
                        componentFilter { id -> id is ProjectComponentIdentifier }
                        attributes.attribute(Usage.USAGE_ATTRIBUTE, usage)
                    }
                    .artifacts
                    .resolvedArtifacts
            }
            .map(::toLibraries)
            .map { all -> all.map { Library("composeResources of ${it.name}", it.file) } }
    }

    private fun toLibraries(artifacts: Set<ResolvedArtifactResult>): List<Library> = artifacts.map {
        val id = it.id.componentIdentifier
        // its version stands for the content
        Library(nameOf(id), it.file.takeIf { id !is ModuleComponentIdentifier })
    }

    /** Gradle calls a build that is included like its folder, which can have any name. */
    private fun nameOf(id: ComponentIdentifier): String {
        if (id !is ProjectComponentIdentifier) return id.displayName
        val path = id.projectPath.takeIf { it != ":" } ?: ":${id.projectName}"
        return "project '$path'"
    }

    override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<List<SubpluginOption>> {
        val target = kotlinCompilation.target
        val project = target.project
        val overdub = project.extensions.getByType(OverdubExtension::class.java)
        val mode = overdub.mode.get()
        val release = releaseOf(project, overdub)
        val isUpdate = mode == OverdubMode.PATCH || mode == OverdubMode.DEV
        val build = project.layout.buildDirectory
        // Only an update for a release is compared with that release, everything else with the
        // last normal build on this machine.
        fun installed(file: String) =
            if (mode == OverdubMode.PATCH)
                overdub.releases.file(release.map { "$it/${target.name}.$file" })
            else build.file("overdub/installed/${target.name}.$file")
        val manifest = installed("manifest")
        val output = build.dir("overdub/${mode.name.lowercase()}/${target.name}")
        val updateClasses = build.dir("overdub/classes/${mode.name.lowercase()}/${target.name}")
        val patch = output.map { it.file(CheckUpdate.UPDATE) }
        val report = output.map { it.file("report.txt") }
        val refused = output.map { it.file(CheckUpdate.REFUSED) }
        val resources = composeResources(kotlinCompilation)
        val libraryList = installed("libraries")
        val libraries = librariesOf(kotlinCompilation)

        // not in `output`, which the compile task empties before it starts
        val contents = build.file("overdub/contents/${target.name}.txt")
        val absentPackages = project.layout.buildDirectory.file("overdub/absent/${target.name}.txt")
        val compileOnly = compileOnly(kotlinCompilation)

        val suffix = target.name.replaceFirstChar(Char::uppercase)
        val switch =
            project.tasks.register("overdubMode$suffix", SwitchMode::class.java) {
                this.mode.set(mode.name)
                last.set(build.file("overdub/mode/${target.name}.txt"))
                written.from(output)
                if (isUpdate) written.from(updateClasses)
                else
                    written.from(
                        manifest,
                        libraryList,
                        kotlinCompilation.compileTaskProvider.flatMap {
                            (it as KotlinCompileTool).destinationDirectory.locationOnly
                        },
                    )
            }
        kotlinCompilation.compileTaskProvider.configure {
            dependsOn(switch)
            doFirst(WriteCompileOnlyPackages(absentPackages, compileOnly))
            inputs.property("overdub.version", VERSION)
            inputs.property("overdub.api", overdub.api)
            if (isUpdate) inputs.file(manifest).withPropertyName("overdub.manifest")
            else outputs.file(manifest).withPropertyName("overdub.manifest")
            // Kotlin sees only what others can call. A change inside of a function counts, too.
            inputs
                .files(libraries.map { all -> all.mapNotNull { it.file } })
                .withPropertyName("overdub.modules")
            inputs.property("overdub.libraries", libraries.map { all -> all.map { it.name } })
            reads(resources)
            val files = otherFiles(kotlinCompilation, this)
            inputs
                .files(files)
                .withPropertyName("overdub.files")
                .withPathSensitivity(PathSensitivity.RELATIVE)
            if (isUpdate) {
                inputs.file(libraryList).withPropertyName("overdub.libraryList")
                // Hot reload must not even see such an update. Otherwise the compiler goes first,
                // because a mistake in the code is always a mistake.
                if (mode == OverdubMode.DEV) doFirst(CompareContents(libraryList, contents, null))
                else doLast(CompareContents(libraryList, contents, output))
            } else {
                outputs.file(libraryList).withPropertyName("overdub.libraryList")
                doLast(KeepContents(contents, libraryList))
            }
            // after the other `doFirst`, so that it runs before them
            doFirst(WriteContents(contents, libraries, files, project))
            if (mode != OverdubMode.HOST) outputs.dir(output).withPropertyName("overdub.output")
            // Overdub compares the whole module, so it has to see all of it in every build.
            if (this is KotlinCompile) incremental = false
            // The classes of the installed version stay where they are: a running app loads more of
            // them, and nothing else may use those of an update.
            if (isUpdate) (this as KotlinCompileTool).destinationDirectory.set(updateClasses)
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
                overdub.api.map { api ->
                    api.flatMap { listOf("-P", "plugin:$SURFACE_ID:api=$it") }
                }
            )
        }

        if (isUpdate) registerUpdate(kotlinCompilation, manifest, output)
        if (mode == OverdubMode.HOST) {
            val keep =
                project.tasks.register("overdubRelease$suffix", KeepRelease::class.java) {
                    group = "overdub"
                    description = "Keeps what updates of the store build for ${target.name} need."
                    dependsOn(kotlinCompilation.compileTaskProvider)
                    this.manifest.set(manifest)
                    this.libraries.set(libraryList)
                    this.releases.set(overdub.releases)
                    this.release.set(release)
                    this.target.set(target.name)
                }
            project.tasks.named("overdubRelease") { dependsOn(keep) }
        }

        return project.provider {
            buildList {
                add(SubpluginOption("mode", mode.name.lowercase()))
                add(SubpluginOption("host", GenerateOverdubSources.HOST_NAME))
                add(SubpluginOption("manifest", manifest.get().asFile.path))
                add(
                    SubpluginOption("resources", resources.get().values.joinToString(pathSeparator))
                )
                overdub.keep.orNull?.let { add(SubpluginOption("keep", it)) }
                if (!isUpdate) add(SubpluginOption("contents", contents.get().asFile.path))
                if (mode != OverdubMode.HOST) add(SubpluginOption("out", patch.get().asFile.path))
                if (isUpdate) {
                    add(SubpluginOption("label", release.get()))
                    add(SubpluginOption("report", report.get().asFile.path))
                    // Hot reload shows them as errors of the compiler.
                    if (mode == OverdubMode.PATCH)
                        add(SubpluginOption("refused", refused.get().asFile.path))
                    if (overdub.full.get()) add(SubpluginOption("full", "1"))
                }
            }
        }
    }

    /**
     * What Compose prepares for every source set of the target: the name of its task and the folder
     * that the task writes. Neither is there in a module without resources.
     */
    private fun composeResources(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<Map<String, File>> {
        val project = kotlinCompilation.target.project
        val prepared =
            project.layout.buildDirectory.dir(
                "generated/compose/resourceGenerator/preparedResources"
            )
        return prepared.map { directory ->
            kotlinCompilation.allKotlinSourceSets
                .map { it.name }
                .sorted()
                .associate { name ->
                    "prepareComposeResourcesTaskFor${name.replaceFirstChar(Char::uppercase)}" to
                        directory.dir("$name/composeResources").asFile
                }
        }
    }

    /** The generated code does not tell about a change in `composeResources/files`. */
    private fun Task.reads(resources: Provider<Map<String, File>>) {
        inputs
            .files(resources.map { it.values })
            .withPropertyName("overdub.resources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        dependsOn(resources.map { all -> all.keys.filter { it in project.tasks.names } })
    }

    /** The compile tasks have other names for Android than for the rest, these do not. */
    private fun registerUpdate(
        compilation: KotlinCompilation<*>,
        manifest: Provider<RegularFile>,
        output: Provider<Directory>,
    ) {
        val name = compilation.target.name
        val project = compilation.target.project
        val update =
            project.tasks.register(
                "overdubUpdate" + name.replaceFirstChar(Char::uppercase),
                CheckUpdate::class.java,
            ) {
                group = "overdub"
                description = "Builds an update for $name."
                dependsOn(compilation.compileTaskProvider)
                this.output.set(output)
                target.set(name)
                // only for `overdub update`, which reads the reasons itself
                enabled = project.providers.gradleProperty("overdub.refused").orNull != "ok"
            }
        project.tasks.named("overdubUpdate") {
            // A release does not have a target that was added after it.
            dependsOn(manifest.map { if (it.asFile.exists()) listOf(update) else emptyList() })
        }
    }

    /**
     * What this module puts into the app besides Kotlin code and what Java adds. No update can
     * change these files. Those of Compose are not here: it can bring them, see [composeResources].
     */
    private fun otherFiles(compilation: KotlinCompilation<*>, compile: Task): FileCollection {
        val project = compilation.target.project
        val files = project.objects.fileCollection()
        if (compile is KotlinCompile) files.from(compile.javaSources)
        // Kotlin does not put them into an app for iOS.
        if (compilation.platformType != KotlinPlatformType.native)
            files.from(
                Callable {
                    compilation.allKotlinSourceSets.map {
                        it.resources.matching { exclude("composeResources/**") }
                    }
                }
            )
        if (compilation.platformType == KotlinPlatformType.androidJvm)
            files.from(
                project.fileTree("src/${compilation.defaultSourceSet.name}").apply {
                    include("AndroidManifest.xml", "assets/**", "jniLibs/**", "res/**")
                }
            )
        return files
    }

    /** Libraries that the code is compiled against, but that are not in the finished app. */
    private fun compileOnly(kotlinCompilation: KotlinCompilation<*>): Provider<List<File>> {
        val project = kotlinCompilation.target.project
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
        return artifactsOf(kotlinCompilation, kotlinCompilation.compileDependencyConfigurationName)
            .zip(components) { artifacts, root ->
                val present = componentsOf(root).map(::name).toSet()
                artifacts.filter { name(it.id.componentIdentifier) !in present }.map { it.file }
            }
            .zip(plain) { files, present -> files - present.map { it.file }.toSet() }
    }

    /** Everything that ends up in the app. */
    private fun componentsOf(root: ResolvedComponentResult): Set<ComponentIdentifier> {
        val seen = HashSet<ResolvedComponentResult>()
        val open = ArrayDeque(listOf(root))
        while (open.isNotEmpty()) {
            val component = open.removeFirst()
            if (!seen.add(component)) continue
            component.dependencies.filterIsInstance<ResolvedDependencyResult>().mapTo(open) {
                it.selected
            }
        }
        return seen.mapTo(HashSet()) { it.id }
    }

    internal companion object {
        const val ANDROID_CLASSES = "android-classes-jar"
        /** What else a module gives to an Android app. */
        val ANDROID_FILES =
            listOf("java-res", "res", "assets", "jni", "manifest").map { "android-$it" }
        const val GROUP = "at.quickme.overdub"
        const val SURFACE_ID = "at.quickme.overdub.surface"
        const val COMPOSE_ID = "androidx.compose.compiler.plugins.kotlin"
        val VERSION: String by lazy {
            GenerateOverdubSources.resource("overdub-version.txt").trim()
        }
    }
}
