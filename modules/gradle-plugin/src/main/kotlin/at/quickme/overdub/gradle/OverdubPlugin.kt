package at.quickme.overdub.gradle

import java.io.File
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.type.ArtifactTypeDefinition.ARTIFACT_TYPE_ATTRIBUTE
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.bundling.Jar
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
        overdub.releases.convention(target.layout.projectDirectory.dir("overdub"))
        overdub.full.convention(
            target.providers.gradleProperty("overdub.full").map(String::toBoolean).orElse(false)
        )

        val modules = AppModules(target)
        target.tasks.register("overdubRelease") {
            group = "overdub"
            description = "Keeps what updates of this store build need, for all targets."
            val isApp = overdub.release.map { true }.orElse(false)
            val hasApp = target.provider { modules.hasApp }
            onlyIf("only the module that starts the app has a release") {
                isApp.get() || !hasApp.get()
            }
            doFirst {
                if (!hasApp.get())
                    throw GradleException(
                        "Overdub: set overdub { release = \"…\" } in the module that starts the app"
                    )
            }
        }

        val sources =
            target.tasks.register("generateOverdubSources", GenerateOverdubSources::class.java) {
                version.set(VERSION)
                templates.set(target.provider { templatesFor(target) })
                module.set(target.provider { moduleOf(target, overdub) })
                output.set(target.layout.buildDirectory.dir("generated/overdub/commonMain/kotlin"))
            }
        target.plugins.withId("org.jetbrains.kotlin.multiplatform") {
            val kotlin = target.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kotlin.sourceSets.named("commonMain") {
                this.kotlin.srcDir(sources)
                dependencies { implementation("$GROUP:overdub-runtime:$VERSION") }
            }
            kotlin.targets.configureEach {
                if (platformType != KotlinPlatformType.common)
                    compilations
                        .matching { it.name == KotlinCompilation.MAIN_COMPILATION_NAME }
                        .configureEach { addCoroutines(this, overdub) }
            }
        }
    }

    /** What the package of the generated code ends with. Empty for the module that starts the app. */
    private fun moduleOf(project: Project, overdub: OverdubExtension) =
        if (overdub.release.isPresent) "" else AppModules.packageOf(project.path)

    /** A module without coroutines could not compile the template for them. */
    private fun addCoroutines(compilation: KotlinCompilation<*>, overdub: OverdubExtension) {
        val project = compilation.target.project
        val name = compilation.target.name
        val classpath =
            project.configurations.named(compilation.compileDependencyConfigurationName)
        val sources =
            project.tasks.register(
                "generateOverdubCoroutines" + name.replaceFirstChar(Char::uppercase),
                GenerateCoroutines::class.java,
            ) {
                version.set(VERSION)
                module.set(project.provider { moduleOf(project, overdub) })
                hasCoroutines.set(
                    classpath.flatMap { configuration ->
                        configuration.incoming.resolutionResult.rootComponent.map { root ->
                            componentsOf(root).any {
                                it is ModuleComponentIdentifier &&
                                    it.group == "org.jetbrains.kotlinx" &&
                                    it.module.startsWith("kotlinx-coroutines-core")
                            }
                        }
                    }
                )
                output.set(
                    project.layout.buildDirectory.dir("generated/overdub/$name/coroutines/kotlin")
                )
            }
        compilation.defaultSourceSet.kotlin.srcDir(sources)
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

    /** A module for Android offers its classes in many forms, so Gradle has to know which one. */
    private fun artifactsOf(
        compilation: KotlinCompilation<*>,
        configuration: String,
        filter: (ComponentIdentifier) -> Boolean,
    ): Provider<Set<ResolvedArtifactResult>> =
        compilation.target.project.configurations.named(configuration).flatMap {
            it.incoming
                .artifactView {
                    componentFilter(filter)
                    if (compilation.platformType == KotlinPlatformType.androidJvm)
                        attributes.attribute(ARTIFACT_TYPE_ATTRIBUTE, ANDROID_CLASSES)
                }
                .artifacts
                .resolvedArtifacts
        }

    /** All that is in the app as it was compiled for the store: no modules with the plugin. */
    private fun librariesOf(compilation: KotlinCompilation<*>): Provider<List<Library>> {
        val modules = AppModules(compilation.target.project)
        val libraries =
            artifactsOf(compilation, compilation.compileDependencyConfigurationName) {
                    !modules.isPart(it)
                }
                .map(::toLibraries)
        // What another module uses with `implementation` is not there while this one is compiled.
        val runtime = compilation.runtimeDependencyConfigurationName ?: return libraries
        val others =
            artifactsOf(compilation, runtime) {
                    it !is ModuleComponentIdentifier && !modules.isPart(it)
                }
                .map(::toLibraries)
        val versions =
            compilation.target.project.configurations.named(runtime).flatMap { configuration ->
                configuration.incoming.resolutionResult.rootComponent.map { root ->
                    componentsOf(root).filterIsInstance<ModuleComponentIdentifier>().map {
                        Library(it.displayName, null)
                    }
                }
            }
        return libraries.zip(others.zip(versions) { a, b -> a + b }) { all, hidden ->
            val names = all.map { it.name }.toSet()
            all + hidden.filter { it.name !in names }
        }
    }

    private fun toLibraries(artifacts: Set<ResolvedArtifactResult>): List<Library> = artifacts.map {
        val id = it.id.componentIdentifier
        // its version stands for the content
        Library(id.displayName, it.file.takeIf { id !is ModuleComponentIdentifier })
    }

    override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<List<SubpluginOption>> {
        val target = kotlinCompilation.target
        val project = target.project
        val overdub = project.extensions.getByType(OverdubExtension::class.java)
        val mode = overdub.mode.get()
        val isUpdate = mode == OverdubMode.PATCH || mode == OverdubMode.DEV
        val module = moduleOf(project, overdub)
        val isApp = module.isEmpty()
        val modules = AppModules(project)
        if (isApp) modules.addApp(overdub.releases.dir(overdub.release)) else modules.addPart()
        val hostName = GenerateOverdubSources.hostName(module)
        val build = project.layout.buildDirectory
        // Only an update for a release is compared with that release, everything else with the
        // last normal build on this machine.
        fun installed(file: String) =
            if (mode == OverdubMode.PATCH && !isApp) modules.installed(target.name)
            else if (mode == OverdubMode.PATCH)
                overdub.releases.file(overdub.release.map { "$it/${target.name}.$file" })
            else build.file("overdub/installed/${target.name}.$file")
        val manifest = installed("manifest")
        val output = build.dir("overdub/${mode.name.lowercase()}/${target.name}")
        val updateClasses = build.dir("overdub/classes/${mode.name.lowercase()}/${target.name}")
        val patch = output.map { it.file(if (isApp) "update.ovd" else "part.ovd") }
        val report = output.map { it.file("report.txt") }
        val resources =
            project.layout.buildDirectory.dir(
                "generated/compose/resourceGenerator/preparedResources"
            )
        val libraryList = installed("libraries")
        val libraries = librariesOf(kotlinCompilation)

        // not in `output`, which the compile task empties before it starts
        val absentPackages = project.layout.buildDirectory.file("overdub/absent/${target.name}.txt")
        val compileOnly = compileOnly(kotlinCompilation)
        val used = modules.usedBy(kotlinCompilation)
        val users = modules.users(kotlinCompilation)
        val moduleList = build.file("overdub/modules/${target.name}.txt")
        if (!isApp) {
            modules.offer(kotlinCompilation, if (mode == OverdubMode.HOST) manifest else patch)
            // a running app still loads classes from the JAR of its own version
            if (isUpdate)
                project.tasks
                    .withType(Jar::class.java)
                    .matching { it.name == target.artifactsTaskName }
                    .configureEach {
                        destinationDirectory.set(build.dir("overdub/libs/${mode.name.lowercase()}"))
                    }
        }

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
            doFirst(WriteModules(moduleList, used, users))
            inputs.files(used.map { it.values }).withPropertyName("overdub.data")
            inputs.property("overdub.users", users)
            inputs.property("overdub.version", VERSION)
            inputs.property("overdub.api", overdub.api)
            if (isUpdate) inputs.files(manifest).withPropertyName("overdub.manifest")
            else outputs.file(manifest).withPropertyName("overdub.manifest")
            // Kotlin sees only what others can call. A change inside of a function counts, too.
            inputs
                .files(libraries.map { all -> all.mapNotNull { it.file } })
                .withPropertyName("overdub.modules")
            inputs.property("overdub.libraries", libraries.map { all -> all.map { it.name } })
            if (!isApp) {
                // The module that starts the app looks after the libraries of all of them.
            } else if (isUpdate) {
                inputs.file(libraryList).withPropertyName("overdub.libraryList")
                doFirst(CompareLibraries(libraryList, libraries))
            } else {
                outputs.file(libraryList).withPropertyName("overdub.libraryList")
                doLast(WriteLibraries(libraryList, libraries))
            }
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
                "plugin:$SURFACE_ID:host=$hostName",
            )
            compilerOptions.freeCompilerArgs.addAll(
                absentPackages.map {
                    listOf(SURFACE_ID, GROUP).flatMap { id ->
                        listOf("-P", "plugin:$id:absent=${it.asFile.path}")
                    }
                }
            )
            compilerOptions.freeCompilerArgs.addAll(
                moduleList.map { file ->
                    listOf(SURFACE_ID, GROUP).flatMap { id ->
                        listOf("-P", "plugin:$id:modules=${file.asFile.path}")
                    }
                }
            )
            // What every update may use is in the module that starts the app.
            if (!isApp)
                compilerOptions.freeCompilerArgs.addAll("-P", "plugin:$SURFACE_ID:defaults=off")
            compilerOptions.freeCompilerArgs.addAll(
                overdub.api.map { api ->
                    api.flatMap { listOf("-P", "plugin:$SURFACE_ID:api=$it") }
                }
            )
        }

        // The compile tasks have other names for Android than for the rest.
        if (isUpdate && isApp)
            project.tasks.register("overdubUpdate$suffix") {
                group = "overdub"
                description = "Builds an update for ${target.name}."
                dependsOn(kotlinCompilation.compileTaskProvider)
            }
        if (mode == OverdubMode.HOST && isApp) {
            val keep =
                project.tasks.register("overdubRelease$suffix", KeepRelease::class.java) {
                    group = "overdub"
                    description = "Keeps what updates of the store build for ${target.name} need."
                    dependsOn(kotlinCompilation.compileTaskProvider)
                    this.manifest.set(manifest)
                    this.libraries.set(libraryList)
                    this.modules.set(used)
                    this.releases.set(overdub.releases)
                    this.release.set(overdub.release)
                    this.target.set(target.name)
                }
            project.tasks.named("overdubRelease") { dependsOn(keep) }
        }

        return project.provider {
            buildList {
                add(SubpluginOption("mode", mode.name.lowercase()))
                add(SubpluginOption("host", hostName))
                if (!isApp) add(SubpluginOption("part", project.path))
                add(SubpluginOption("manifest", manifest.get().asFile.path))
                overdub.keep.orNull?.let { add(SubpluginOption("keep", it)) }
                if (mode != OverdubMode.HOST) add(SubpluginOption("out", patch.get().asFile.path))
                if (isUpdate) {
                    if (isApp) add(SubpluginOption("label", overdub.release.get()))
                    add(SubpluginOption("report", report.get().asFile.path))
                    if (isApp && overdub.full.get()) add(SubpluginOption("full", "1"))
                    // The accessors contain a hash of every text, so they are the task's input.
                    add(SubpluginOption("resources", resources.get().asFile.path))
                }
            }
        }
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
        return artifactsOf(kotlinCompilation, kotlinCompilation.compileDependencyConfigurationName) {
                true
            }
            .zip(components) { artifacts, root ->
                val present = componentsOf(root).map(::name).toSet()
                artifacts.filter { name(it.id.componentIdentifier) !in present }.map { it.file }
            }
            .zip(plain) { files, present -> files - present.map { it.file }.toSet() }
    }

    /** Everything that ends up in the app. */
    private fun componentsOf(root: ResolvedComponentResult): Set<ComponentIdentifier> =
        AppModules.allOf(root).mapTo(HashSet()) { it.id }

    internal companion object {
        const val ANDROID_CLASSES = "android-classes-jar"
        const val GROUP = "at.quickme.overdub"
        const val SURFACE_ID = "at.quickme.overdub.surface"
        const val COMPOSE_ID = "androidx.compose.compiler.plugins.kotlin"
        val VERSION: String by lazy {
            GenerateOverdubSources.resource("overdub-version.txt").trim()
        }
    }
}
