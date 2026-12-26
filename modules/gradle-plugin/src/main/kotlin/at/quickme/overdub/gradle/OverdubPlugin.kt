package at.quickme.overdub.gradle

import java.io.File
import java.io.File.pathSeparator
import java.util.concurrent.Callable
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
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
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.bundling.Jar
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilerPluginSupportPlugin
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import org.jetbrains.kotlin.gradle.plugin.KotlinTarget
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
        overdub.universal.convention(
            target.providers
                .gradleProperty("overdub.universal")
                .map(String::toBoolean)
                .orElse(devServerFor(target).map { true }.orElse(false))
        )
        overdub.full.convention(
            target.providers.gradleProperty("overdub.full").map(String::toBoolean).orElse(false)
        )

        target.tasks.register("overdubRelease") {
            group = "overdub"
            description = "Keeps what updates of this store build need, for all targets."
            onlyForApp(target, overdub)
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
            onlyForApp(target, overdub)
        }

        val sources =
            target.tasks.register("generateOverdubSources", GenerateOverdubSources::class.java) {
                version.set(VERSION)
                templates.set(commonLibraries(target).map { templatesFor(target, it) })
                module.set(target.provider { moduleOf(target, overdub) })
                devServer.set(devServerFor(target))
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

    /**
     * The key of this checkout, if any module of the build uses `overdub-dev`. It need not be the
     * one with the plugin: an app for Android can have it only in its debug build.
     */
    private fun devServerFor(target: Project): Provider<String> {
        val hasDev = target.provider {
            target.rootProject.allprojects.any { project ->
                project.configurations.any { configuration ->
                    configuration.dependencies.any { it.group == GROUP && it.name == "overdub-dev" }
                }
            }
        }
        val key =
            target.providers.of(DevKeySource::class.java) {
                parameters.file.set(target.rootDir.resolve(".gradle/overdub/dev.key"))
            }
        return hasDev.flatMap { if (it) key else target.provider { null } }
    }

    /** In the other modules a task for a whole app has nothing to do. */
    private fun Task.onlyForApp(target: Project, overdub: OverdubExtension) {
        val modules = AppModules(target)
        val isApp = overdub.release.map { true }.orElse(false)
        val hasApp = target.provider { modules.hasApp }
        onlyIf("only the module that starts the app has a release") { isApp.get() || !hasApp.get() }
        doFirst {
            if (!hasApp.get())
                throw GradleException(
                    "Overdub: set overdub { release = \"…\" } in the module that starts the app"
                )
        }
    }

    /** `-Poverdub.release=1.3.0` goes before the build file, for updates of older versions. */
    private fun releaseOf(project: Project, overdub: OverdubExtension): Provider<String> =
        project.providers.gradleProperty("overdub.release").orElse(overdub.release)

    /**
     * What the package of the generated code ends with. Empty for the module that starts the app.
     */
    private fun moduleOf(project: Project, overdub: OverdubExtension) =
        if (overdub.release.isPresent) "" else AppModules.packageOf(project.path)

    /** A module without coroutines could not compile the template for them. */
    private fun addCoroutines(compilation: KotlinCompilation<*>, overdub: OverdubExtension) {
        val project = compilation.target.project
        val name = compilation.target.name
        val classpath = project.configurations.named(compilation.compileDependencyConfigurationName)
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

    private fun templatesFor(project: Project, libraries: Set<String>) = buildList {
        add("Stdlib.kt")
        if (project.plugins.hasPlugin("org.jetbrains.kotlin.plugin.compose")) add("Compose.kt")
        if (project.plugins.hasPlugin("org.jetbrains.kotlin.plugin.serialization"))
            add("Serialization.kt")
        if ("org.jetbrains.compose.components:components-resources" in libraries) {
            add("Resources.kt")
            // Without these an update that changes what the module shows is refused.
            if ("Compose.kt" in this && "org.jetbrains.compose.ui:ui" in libraries)
                add("ResourceFiles.kt")
        }
    }

    /**
     * The libraries that `commonMain` can use, also those that it only gets through `api` of
     * another module. All targets have to see them: for iOS and macOS, Kotlin also shows what
     * another module has with `implementation`.
     */
    private fun commonLibraries(project: Project): Provider<Set<String>> {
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

    /** All that is in the app as it was compiled for the store: no modules with the plugin. */
    private fun librariesOf(compilation: KotlinCompilation<*>): Provider<List<Library>> {
        val parts = AppModules(compilation.target.project)
        val compiled =
            artifactsOf(compilation, compilation.compileDependencyConfigurationName) {
                !parts.isPart(it)
            }
        // What another module uses with implementation need not be on our compile classpath.
        val runtime =
            compilation.runtimeDependencyConfigurationName
                ?: return compiled.map(::toLibraries).zip(composeResourcesOf(compilation)) { a, b ->
                    a + b
                }
        val libraries =
            if (compilation.platformType == KotlinPlatformType.jvm) {
                val packaged = artifactsOf(compilation, runtime) { it is ModuleComponentIdentifier }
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
                        if (both) Library(id.displayName, null, artifact.file)
                        else library(artifact)
                    }
                }
            } else compiled.map(::toLibraries)
        fun modules(type: String) =
            artifactsOf(compilation, runtime, type) {
                it !is ModuleComponentIdentifier && !parts.isPart(it)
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
        val parts = AppModules(project)
        val usage = project.objects.named(Usage::class.java, "kotlin-multiplatformresources")
        return project.configurations
            .named(compilation.compileDependencyConfigurationName)
            .flatMap {
                it.incoming
                    .artifactView {
                        withVariantReselection()
                        componentFilter { it is ProjectComponentIdentifier && !parts.isPart(it) }
                        attributes.attribute(Usage.USAGE_ATTRIBUTE, usage)
                    }
                    .artifacts
                    .resolvedArtifacts
            }
            .map(::toLibraries)
            .map { all -> all.map { Library("composeResources of ${it.name}", it.file) } }
    }

    private fun toLibraries(artifacts: Set<ResolvedArtifactResult>) = artifacts.map(::library)

    private fun library(artifact: ResolvedArtifactResult): Library {
        val id = artifact.id.componentIdentifier
        return Library(nameOf(id), artifact.file.takeIf { id !is ModuleComponentIdentifier })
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
        val module = moduleOf(project, overdub)
        val isApp = module.isEmpty()
        val modules = AppModules(project)
        if (isApp) modules.addApp(overdub.releases.dir(release)) else modules.addPart()
        val hostName = GenerateOverdubSources.hostName(module)
        val build = project.layout.buildDirectory
        // Only an update for a release is compared with that release, everything else with the
        // last normal build on this machine.
        fun installed(file: String) =
            if (mode == OverdubMode.PATCH && !isApp) modules.installed(target.name)
            else if (mode == OverdubMode.PATCH)
                overdub.releases.file(release.map { "$it/${target.name}.$file" })
            else build.file("overdub/installed/${target.name}.$file")
        val manifest = installed("manifest")
        val output = build.dir("overdub/${mode.name.lowercase()}/${target.name}")
        val updateClasses = build.dir("overdub/classes/${mode.name.lowercase()}/${target.name}")
        val patch = output.map { it.file(updateName(isApp)) }
        val resources = composeResources(kotlinCompilation)
        val libraryList = installed("libraries")
        val libraries = librariesOf(kotlinCompilation)

        // not in `output`, which the compile task empties before it starts
        val contents = build.file("overdub/contents/${target.name}.txt")
        val absentPackages = project.layout.buildDirectory.file("overdub/absent/${target.name}.txt")
        val compileOnly = compileOnly(kotlinCompilation)
        val used = modules.usedBy(kotlinCompilation)
        val onlyToCompile = modules.onlyToCompile(kotlinCompilation)
        val checkStarter = CheckStarter(project.path, modules.otherStarters(kotlinCompilation))
        val users = modules.users(kotlinCompilation)
        val moduleList = build.file("overdub/modules/${target.name}.txt")
        if (!isApp) {
            modules.offer(kotlinCompilation, if (mode == OverdubMode.HOST) manifest else patch)
            if (isUpdate) moveJar(target, mode)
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
            // Only the app contains all of them, also those that the other modules do not see.
            val others = if (isApp) libraries else project.provider { emptyList() }
            doFirst(WriteModules(moduleList, used, onlyToCompile, users, others))
            if (isApp && mode == OverdubMode.PATCH) doFirst(checkStarter)
            inputs
                .files(used.map { it.values }, onlyToCompile.map { it.values })
                .withPropertyName("overdub.data")
            inputs.property("overdub.compileOnly", onlyToCompile.map { it.keys })
            inputs.property("overdub.users", users)
            inputs.property("overdub.version", VERSION)
            inputs.property("overdub.api", overdub.api)
            if (isUpdate) inputs.files(manifest).withPropertyName("overdub.manifest")
            else outputs.file(manifest).withPropertyName("overdub.manifest")
            // Kotlin sees only what others can call. A change inside of a function counts, too.
            inputs
                .files(libraries.map { all -> all.mapNotNull { it.input } })
                .withPropertyName("overdub.modules")
            inputs.property("overdub.libraries", libraries.map { all -> all.map { it.name } })
            reads(resources)
            val files = otherFiles(kotlinCompilation, this)
            inputs
                .files(files)
                .withPropertyName("overdub.files")
                .withPathSensitivity(PathSensitivity.RELATIVE)
            // The module that starts the app looks after the libraries of all of them.
            // In the others the compiler compares the files.
            if (isApp) keepOrCompare(this, mode, libraryList, contents, output)
            // after the other `doFirst`, so that it runs before them
            doFirst(WriteContents(contents, others, files, project))
            if (mode != OverdubMode.HOST) outputs.dir(output).withPropertyName("overdub.output")
            // Overdub compares the whole module, so it has to see all of it in every build.
            if (this is KotlinCompile) incremental = false
            // The classes of the installed version stay where they are: a running app loads more of
            // them, and nothing else may use those of an update.
            if (isUpdate) (this as KotlinCompileTool).destinationDirectory.set(updateClasses)
            compilerOptions.freeCompilerArgs.addAll(
                "-Xcompiler-plugin-order=$SURFACE_ID>$COMPOSE_ID",
                "-Xcompiler-plugin-order=$COMPOSE_ID>$GROUP",
                // also in a module without the compiler plugin of Compose
                "-Xcompiler-plugin-order=$SURFACE_ID>$GROUP",
            )
            fun option(id: String, name: String, value: String) =
                listOf("-P", "plugin:$id:$name=$value")
            compilerOptions.freeCompilerArgs.addAll(option(SURFACE_ID, "host", hostName))
            // What every update may use is in the module that starts the app.
            if (!isApp)
                compilerOptions.freeCompilerArgs.addAll(option(SURFACE_ID, "defaults", "off"))
            for ((name, file) in
                mapOf("absent" to absentPackages, "modules" to moduleList)) compilerOptions
                .freeCompilerArgs
                .addAll(
                    file.map {
                        listOf(SURFACE_ID, GROUP).flatMap { id ->
                            option(id, name, it.asFile.path)
                        }
                    }
                )
            compilerOptions.freeCompilerArgs.addAll(
                overdub.api.map { api -> api.flatMap { option(SURFACE_ID, "api", it) } }
            )
        }

        if (isUpdate && isApp) registerUpdate(kotlinCompilation, manifest, output)
        if (mode == OverdubMode.HOST && isApp)
            registerRelease(kotlinCompilation, overdub.releases, release) {
                this.manifest.set(manifest)
                this.libraries.set(libraryList)
                this.modules.set(used.zip(onlyToCompile) { a, b -> a + b })
                doFirst(checkStarter)
            }

        return project.provider {
            optionsOf(project, overdub, module, output.get(), target.name) +
                SubpluginOption("resources", resources.get().values.joinToString(pathSeparator)) +
                SubpluginOption("manifest", manifest.get().asFile.path) +
                SubpluginOption("contents", contents.get().asFile.path)
        }
    }

    /** @param output what an update build writes into */
    private fun optionsOf(
        project: Project,
        overdub: OverdubExtension,
        module: String,
        output: Directory,
        target: String,
    ): List<SubpluginOption> = buildList {
        val mode = overdub.mode.get()
        val isApp = module.isEmpty()
        fun option(name: String, value: String) = add(SubpluginOption(name, value))
        option("mode", mode.name.lowercase())
        option("host", GenerateOverdubSources.hostName(module))
        if (isApp && !overdub.full.get()) {
            val storage = if (overdub.universal.get()) "embed" else "external"
            option("universal", "$storage ${project.path}/$target")
        }
        if (!isApp) option("part", project.path)
        overdub.keep.orNull?.let { option("keep", it) }
        if (mode != OverdubMode.HOST) option("out", output.file(updateName(isApp)).asFile.path)
        if (mode == OverdubMode.PATCH || mode == OverdubMode.DEV) {
            if (isApp) option("label", releaseOf(project, overdub).get())
            option("report", output.file("report.txt").asFile.path)
            // Hot reload shows them as errors of the compiler.
            if (isApp && mode == OverdubMode.PATCH)
                option("refused", output.file(CheckUpdate.REFUSED).asFile.path)
            if (isApp && overdub.full.get()) option("full", "1")
        }
    }

    private fun updateName(isApp: Boolean) = if (isApp) CheckUpdate.UPDATE else "part.ovd"

    private fun keepOrCompare(
        task: Task,
        mode: OverdubMode,
        list: Provider<RegularFile>,
        contents: Provider<RegularFile>,
        output: Provider<Directory>,
    ) {
        if (mode == OverdubMode.PATCH || mode == OverdubMode.DEV) {
            task.inputs.file(list).withPropertyName("overdub.libraryList")
            // Hot reload must not even see such an update. Otherwise the compiler goes first,
            // because a mistake in the code is always a mistake.
            if (mode == OverdubMode.DEV) task.doFirst(CompareContents(list, contents, null))
            else task.doLast(CompareContents(list, contents, output))
        } else {
            task.outputs.file(list).withPropertyName("overdub.libraryList")
            task.doLast(KeepContents(contents, list))
        }
    }

    /** A running app still loads classes from the JAR of its own version. */
    private fun moveJar(target: KotlinTarget, mode: OverdubMode) {
        val folder =
            target.project.layout.buildDirectory.dir("overdub/libs/${mode.name.lowercase()}")
        target.project.tasks
            .withType(Jar::class.java)
            .matching { it.name == target.artifactsTaskName }
            .configureEach { destinationDirectory.set(folder) }
    }

    private fun registerRelease(
        compilation: KotlinCompilation<*>,
        folder: Provider<Directory>,
        version: Provider<String>,
        files: KeepRelease.() -> Unit,
    ) {
        val name = compilation.target.name
        val tasks = compilation.target.project.tasks
        val keep =
            tasks.register(
                "overdubRelease" + name.replaceFirstChar(Char::uppercase),
                KeepRelease::class.java,
            ) {
                group = "overdub"
                description = "Keeps what updates of the store build for $name need."
                dependsOn(compilation.compileTaskProvider)
                releases.set(folder)
                release.set(version)
                target.set(name)
                files()
            }
        tasks.named("overdubRelease") { dependsOn(keep) }
    }

    /**
     * What Compose prepares for every source set of the target: the name of its task and the folder
     * that the task writes. Neither is there in a module without resources.
     */
    private fun composeResources(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<Map<String, File>> {
        val project = kotlinCompilation.target.project
        val prepared = project.layout.buildDirectory.dir(PREPARED)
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
        val modules = AppModules(project)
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
                !modules.isPart(it)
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
        /** What else a module gives to an Android app. */
        val ANDROID_FILES =
            listOf("java-res", "res", "assets", "jni", "manifest").map { "android-$it" }
        const val PREPARED = "generated/compose/resourceGenerator/preparedResources"
        const val GROUP = "at.quickme.overdub"
        const val SURFACE_ID = "at.quickme.overdub.surface"
        const val COMPOSE_ID = "androidx.compose.compiler.plugins.kotlin"
        val VERSION: String by lazy {
            GenerateOverdubSources.resource("overdub-version.txt").trim()
        }
    }
}
