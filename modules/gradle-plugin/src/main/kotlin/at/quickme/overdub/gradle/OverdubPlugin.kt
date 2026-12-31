package at.quickme.overdub.gradle

import java.io.File
import java.io.File.pathSeparator
import java.util.concurrent.Callable
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.bundling.Jar
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinProjectExtension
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
    private lateinit var compilerVersion: Provider<String>
    private lateinit var androidFiles: FileCollection

    /** The version of the compiler plugin: ours, or the one that has built the release. */
    private lateinit var pluginVersion: Provider<String>

    @OptIn(
        org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi::class,
        org.jetbrains.kotlin.buildtools.api.ExperimentalBuildToolsApi::class,
    )
    override fun apply(target: Project) {
        // The build script can select a different compiler after applying the Gradle plugins.
        compilerVersion = target.provider {
            target.extensions.getByType(KotlinProjectExtension::class.java).compilerVersion.get()
        }
        // An included build has its `release`, and with it the mode, only after its build script.
        pluginVersion = target.provider {
            target.releaseBuiltWith.takeIf {
                target.overdubMode.get() == OverdubMode.HOST && target.describe != Describe.THIS
            } ?: VERSION
        }
        val overdub = target.extensions.create("overdub", OverdubExtension::class.java)
        androidFiles = androidFiles(target)
        target.requireMultiplatform()
        val devKey = devServerFor(target)
        overdub.embedInventory.convention(
            target.providers
                .gradleProperty("overdub.embedInventory")
                .map(String::toBoolean)
                .orElse(devKey.map { true }.orElse(false))
        )

        target.tasks.register("overdubRelease") {
            group = "overdub"
            description = "Keeps what updates of this store build need, for all targets."
            onlyForApp(target, overdub)
        }
        target.tasks.register("overdubDescribe") {
            group = "overdub"
            description =
                "Only for `overdub update`: writes down what a plugin makes of the source."
            onlyForApp(target, overdub)
        }
        target.tasks.register("overdubUpdate") {
            group = "overdub"
            description = "Builds the updates of a release for all targets that it has."
            doFirst(
                RequireRelease(
                    target.overdubMode,
                    target.keptReleases.dir(releaseOf(target, overdub)),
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
                devServer.set(devKey)
                publicKeys.set(overdub.publicKeys)
                server.set(overdub.server)
                installed.from(manifestsFor(target, overdub))
                output.set(target.layout.buildDirectory.dir("generated/overdub/commonMain/kotlin"))
            }
        target.plugins.withId("org.jetbrains.kotlin.multiplatform") {
            val kotlin = target.extensions.getByType(KotlinMultiplatformExtension::class.java)
            kotlin.sourceSets.named("commonMain") {
                this.kotlin.srcDir(sources)
                // An update calls what the installed app has. The generated host is a part of what
                // this module offers, and has a type from there.
                val version = target.releaseBuiltWith ?: VERSION
                dependencies { api("$GROUP:overdub-runtime:$version") }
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
                    configuration.dependencies.any {
                        it.group == GROUP &&
                            (it.name == "overdub-dev" || it.name == "overdub-dev-ui")
                    }
                }
            }
        }
        val key =
            target.providers.of(DevKeySource::class.java) {
                parameters.file.set(target.rootDir.resolve(".gradle/overdub/dev.key"))
            }
        return hasDev.flatMap { if (it) key else target.provider { null } }
    }

    /** Of the app that an update is for, see [InstalledFiles]. A normal build has none. */
    private fun manifestsFor(project: Project, overdub: OverdubExtension): Provider<List<Any>> {
        val folder =
            when {
                // Only the module that starts the app has a release.
                project.isForRelease -> project.keptReleases.dir(releaseOf(project, overdub))
                project.overdubMode.get() == OverdubMode.DEV ->
                    project.layout.buildDirectory.dir("overdub/installed")
                else -> project.provider { null }
            }
        return folder
            .map { listOf<Any>(it.asFileTree.matching { include("*.manifest") }) }
            .orElse(emptyList())
    }

    /** `-Poverdub.release=1.3.0` goes before the build file, for updates of older versions. */
    private fun releaseOf(project: Project, overdub: OverdubExtension): Provider<String> =
        project.providers
            .gradleProperty(
                if (project.devRelease != null) "overdub.dev.release" else "overdub.release"
            )
            .orElse(overdub.release)

    /**
     * What the package of the generated code ends with. Empty for the module that starts the app.
     */
    private fun moduleOf(project: Project, overdub: OverdubExtension) =
        when {
            overdub.release.isPresent -> ""
            project.gradle.parent == null -> AppModules.packageOf(project.path)
            // The app can have a module with the same path. The folder of the build does not count,
            // because it can have another name on another machine.
            else -> AppModules.packageOf("included:" + project.rootProject.name + project.path)
        }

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

    override fun getCompilerPluginId() = GROUP

    override fun getPluginArtifact() =
        SubpluginArtifact(GROUP, artifactFor(compilerVersion.get()), pluginVersion.get())

    private fun artifactFor(kotlin: String) =
        COMPILERS[kotlin]
            ?: throw GradleException(
                "Overdub supports Kotlin ${COMPILERS.keys.joinToString(" and ")}. This build uses Kotlin $kotlin."
            )

    override fun isApplicable(kotlinCompilation: KotlinCompilation<*>): Boolean {
        return kotlinCompilation.name == KotlinCompilation.MAIN_COMPILATION_NAME &&
            kotlinCompilation.platformType != KotlinPlatformType.common &&
            kotlinCompilation.target.project.overdubMode.get() != OverdubMode.OFF
    }

    override fun applyToCompilation(
        kotlinCompilation: KotlinCompilation<*>
    ): Provider<List<SubpluginOption>> {
        val target = kotlinCompilation.target
        val project = target.project
        val overdub = project.extensions.getByType(OverdubExtension::class.java)
        val mode = project.overdubMode.get()
        val release = releaseOf(project, overdub)
        val isUpdate = mode == OverdubMode.PATCH || mode == OverdubMode.DEV
        // a store build of the new source that nobody installs
        val describe = project.describe
        val kind = describe?.folder ?: mode.name.lowercase()
        val module = moduleOf(project, overdub)
        val isApp = module.isEmpty()
        val modules = AppModules(project)
        if (isApp) modules.addApp(project.keptReleases.dir(release)) else modules.addPart()
        val hostName = GenerateOverdubSources.hostName(module)
        val build = project.layout.buildDirectory
        val targetName = target.name // the configuration cache cannot keep the target itself
        val described = build.dir("overdub/described/$targetName")
        val hasOwnClasses = isUpdate || describe != null
        val installed = InstalledFiles(project, release, targetName, modules.takeIf { !isApp })
        val manifest = installed.file("manifest")
        val output = build.dir("overdub/$kind/${target.name}")
        val updateClasses = build.dir("overdub/classes/$kind/${target.name}")
        val resources = composeResources(kotlinCompilation)
        val libraryList = installed.file("libraries")
        val libraries = librariesOf(kotlinCompilation)

        // not in `output`, which the compile task empties before it starts
        val contents = build.file("overdub/contents/${target.name}.txt")
        val absentPackages = project.layout.buildDirectory.file("overdub/absent/${target.name}.txt")
        val compileOnly = compileOnly(kotlinCompilation)
        val used = modules.usedBy(kotlinCompilation)
        val onlyToCompile = modules.onlyToCompile(kotlinCompilation)
        val checkStarter = checkStarter(kotlinCompilation, modules)
        val users = modules.users(kotlinCompilation)
        val moduleList = build.file("overdub/modules/${target.name}.txt")
        val incrementalDev = incrementalDev(target, mode)
        val initial = build.dir("overdub/initial/$targetName")
        val arguments = build.file("overdub/arguments/$targetName/options.bin")
        val others = if (isApp) libraries else project.provider { emptyList() }
        val data = used.zip(onlyToCompile) { a, b -> (a + b).values.toList() }
        val writeModules = WriteModules(moduleList, used, onlyToCompile, users, others)
        val compare =
            if (incrementalDev)
                registerComparison(kotlinCompilation, arguments, output, data, isApp, initial) {
                    inputs
                        .files(manifest, contents, absentPackages)
                        .withPropertyName("overdub.comparison")
                    declareUsers(onlyToCompile, users)
                    reads(resources)
                    doFirst(writeModules)
                }
            else null
        if (isApp) modules.offerStart(kotlinCompilation, manifest)
        else {
            modules.offer(
                kotlinCompilation,
                if (mode == OverdubMode.HOST) manifest
                else output.map { it.file(updateName(false)) },
                compare,
            )
            if (hasOwnClasses) moveJar(target, kind)
        }

        val switch =
            registerMode(
                kotlinCompilation,
                kind,
                output,
                updateClasses.takeIf { hasOwnClasses },
                manifest,
                libraryList,
                arguments.takeIf { incrementalDev },
            )
        kotlinCompilation.compileTaskProvider.configure {
            dependsOn(switch)
            doFirst(WriteCompileOnlyPackages(absentPackages, compileOnly))
            // Only the app contains all of them, also those that the other modules do not see.
            doFirst(writeModules)
            if (isApp && mode != OverdubMode.HOST) doFirst(checkStarter)
            if (compare == null) inputs.files(data).withPropertyName("overdub.data")
            declareUsers(onlyToCompile, users)
            if (mode == OverdubMode.PATCH)
                inputs.files(described).withPropertyName("overdub.described")
            if (isUpdate) inputs.files(manifest).withPropertyName("overdub.manifest")
            else outputs.file(manifest).withPropertyName("overdub.manifest")
            reads(resources)
            val files = otherFiles(kotlinCompilation, this)
            declareInputs(overdub, libraries, files)
            // The module that starts the app looks after the libraries of all of them.
            // In the others the compiler compares the files.
            if (isApp) keepOrCompare(this, mode, libraryList, contents, output)
            // after the other `doFirst`, so that it runs before them
            doFirst(WriteContents(contents, others, files, project))
            declareOutputs(mode, output, arguments, incrementalDev)
            // The classes of the installed version stay where they are: a running app loads more of
            // them, and nothing else may use those of an update.
            if (hasOwnClasses) (this as KotlinCompileTool).destinationDirectory.set(updateClasses)
            addOptions(
                compilerOptions.freeCompilerArgs,
                hostName,
                isApp,
                absentPackages,
                moduleList,
                overdub,
            )
        }

        registerScene(kotlinCompilation, overdub, manifest)
        if (isUpdate && isApp) registerUpdate(kotlinCompilation, manifest, output, compare)
        if (describe != null) {
            registerDescription(kotlinCompilation, describe, manifest, described)
            if (isApp) describeIfReleased(kotlinCompilation, release)
        } else if (mode == OverdubMode.HOST && isApp)
            registerRelease(kotlinCompilation, project.keptReleases, release) {
                this.manifest.set(manifest)
                this.libraries.set(libraryList)
                this.modules.set(used.zip(onlyToCompile) { a, b -> a + b })
                doFirst(checkStarter)
            }

        return project.provider {
            optionsOf(project, overdub, module, output.get(), target.name) +
                SubpluginOption("resources", resources.get().values.joinToString(pathSeparator)) +
                SubpluginOption("manifest", manifest.get().asFile.path) +
                SubpluginOption("version", pluginVersion.get()) +
                descriptions(project, described) +
                SubpluginOption("contents", contents.get().asFile.path) +
                if (incrementalDev) listOf(SubpluginOption("initial", initial.get().asFile.path))
                else emptyList()
        }
    }

    private fun checkStarter(compilation: KotlinCompilation<*>, modules: AppModules) =
        CheckStarter(
            compilation.target.project.path,
            modules.otherStarters(compilation),
            modules.startersOfOthers(compilation),
        )

    private fun Task.declareUsers(onlyToCompile: Provider<out Map<String, *>>, users: Any) {
        inputs.property("overdub.compileOnly", onlyToCompile.map { it.keys })
        inputs.property("overdub.users", users)
    }

    private fun Task.declareInputs(
        overdub: OverdubExtension,
        libraries: Provider<List<Library>>,
        files: FileCollection,
    ) {
        inputs.property("overdub.api", overdub.api)
        inputs.property("overdub.version", pluginVersion)
        // Kotlin sees only what others can call. A change inside of a function counts, too.
        inputs
            .files(libraries.map { all -> all.mapNotNull { it.input } })
            .withPropertyName("overdub.modules")
        inputs.property("overdub.libraries", libraries.map { all -> all.map { it.name } })
        inputs
            .files(files)
            .withPropertyName("overdub.files")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }

    private fun Task.declareOutputs(
        mode: OverdubMode,
        output: Provider<Directory>,
        arguments: Provider<RegularFile>,
        incrementalDev: Boolean,
    ) {
        if (incrementalDev) {
            outputs.doNotCacheIf("local compiler arguments and paths") { true }
            outputs
                .dir(arguments.map { it.asFile.parentFile })
                .withPropertyName("overdub.arguments")
            doLast(DevArguments(arguments))
        } else if (mode != OverdubMode.HOST) outputs.dir(output).withPropertyName("overdub.output")
        // An update from the cache could not undo what later ones have refreshed in the app.
        if (mode == OverdubMode.DEV)
            outputs.doNotCacheIf("depends on the updates before it") { true }
        // DevCompare owns the whole-module comparison only on the JVM in dev mode.
        if (this is KotlinCompile) incremental = incrementalDev
    }

    private fun incrementalDev(target: KotlinTarget, mode: OverdubMode): Boolean {
        val project = target.project
        return mode == OverdubMode.DEV &&
            target.platformType == KotlinPlatformType.jvm &&
            !project.providers.gradleProperty("overdub.full").orNull.toBoolean() &&
            project.providers.gradleProperty("overdub.incremental").orNull != "false"
    }

    private fun registerComparison(
        compilation: KotlinCompilation<*>,
        arguments: Provider<RegularFile>,
        output: Provider<Directory>,
        data: Provider<List<File>>,
        isApp: Boolean,
        initial: Provider<Directory>,
        configure: DevCompare.() -> Unit,
    ): Provider<DevCompare> {
        val project = compilation.target.project
        val name = compilation.target.name
        // The compiler and the plugin have to be those of the compile task whose IR they read.
        val compilerFiles = project.configurations.detachedConfiguration()
        compilerFiles.dependencies.addAllLater(
            compilerVersion.map { kotlin ->
                listOf(
                    project.dependencies.create("$GROUP:${artifactFor(kotlin)}:$VERSION"),
                    project.dependencies.create(
                        "org.jetbrains.kotlin:kotlin-compiler-embeddable:$kotlin"
                    ),
                )
            }
        )
        val round =
            project.gradle.sharedServices.registerIfAbsent(
                "overdub.comparison.${project.path}.$name",
                ComparisonRound::class.java,
            ) {}
        compilation.compileTaskProvider.configure {
            // A changed non-file input forces Gradle to rebuild this task once, wherever
            // the project keeps Kotlin's incremental state. Later saves use the same value.
            inputs.property(
                "overdub.retry",
                project.providers.gradleProperty("overdub.retry.$path").orElse(""),
            )
            // Complete IR rounds can compare immediately. Order them after the other parts
            // without making their bodies Kotlin compiler inputs.
            dependsOn(project.files(data))
            localState.register(initial)
            usesService(round)
            doFirst(PrepareComparison(initial, round))
        }
        return project.tasks.register(
            "overdubCompare" + name.replaceFirstChar(Char::uppercase),
            DevCompare::class.java,
        ) {
            compiler.from(compilerFiles)
            this.arguments.set(arguments)
            this.output.set(output)
            cache.set(project.layout.buildDirectory.dir("overdub/incremental/$name"))
            this.round.set(round)
            usesService(round)
            sources.from(compilation.compileTaskProvider.map { (it as KotlinCompile).sources })
            // The app links the code. Other modules need only the facts that can affect
            // their own comparison, including the dependency graph of static initializers.
            val exports = data.map { files -> files.map { File(it.parentFile, "exports") } }
            inputs.files(exports).withPropertyName("overdub.exports")
            if (isApp) inputs.files(data).withPropertyName("overdub.data")
            dependsOn(compilation.compileTaskProvider)
            configure()
        }
    }

    private fun registerMode(
        kotlinCompilation: KotlinCompilation<*>,
        kind: String,
        output: Provider<Directory>,
        updateClasses: Provider<Directory>?,
        manifest: Provider<RegularFile>,
        libraryList: Provider<RegularFile>,
        arguments: Provider<RegularFile>?,
    ): Provider<SwitchMode> {
        val target = kotlinCompilation.target
        val project = target.project
        val build = project.layout.buildDirectory
        val suffix = target.name.replaceFirstChar(Char::uppercase)
        return project.tasks.register("overdubMode$suffix", SwitchMode::class.java) {
            mode.set(kind.uppercase())
            last.set(build.file("overdub/mode/${target.name}.txt"))
            written.from(output, refreshed(project, target.name))
            if (arguments != null) written.from(arguments.map { it.asFile.parentFile })
            if (updateClasses != null) written.from(updateClasses)
            else
                written.from(
                    manifest,
                    libraryList,
                    kotlinCompilation.compileTaskProvider.flatMap {
                        (it as KotlinCompileTool).destinationDirectory.locationOnly
                    },
                )
        }
    }

    private fun addOptions(
        args: org.gradle.api.provider.ListProperty<String>,
        hostName: String,
        isApp: Boolean,
        absentPackages: Provider<RegularFile>,
        moduleList: Provider<RegularFile>,
        overdub: OverdubExtension,
    ) {
        args.addAll(
            "-Xcompiler-plugin-order=$SURFACE_ID>$COMPOSE_ID",
            "-Xcompiler-plugin-order=$COMPOSE_ID>$GROUP",
            // also in a module without the compiler plugin of Compose
            "-Xcompiler-plugin-order=$SURFACE_ID>$GROUP",
        )
        // Otherwise Overdub sees functions without code, if such a plugin was applied later.
        args.addAll(BEFORE.map { "-Xcompiler-plugin-order=$it>$GROUP" })
        fun option(id: String, name: String, value: String) =
            listOf("-P", "plugin:$id:$name=$value")
        args.addAll(option(SURFACE_ID, "host", hostName))
        // What every update may use is in the module that starts the app.
        if (!isApp) args.addAll(option(SURFACE_ID, "defaults", "off"))
        for ((name, file) in mapOf("absent" to absentPackages, "modules" to moduleList)) args
            .addAll(
                file.map {
                    listOf(SURFACE_ID, GROUP).flatMap { id ->
                        option(id, name, it.asFile.path)
                    }
                }
            )
        args.addAll(overdub.api.map { api -> api.flatMap { option(SURFACE_ID, "api", it) } })
    }

    private fun registerScene(
        kotlinCompilation: KotlinCompilation<*>,
        overdub: OverdubExtension,
        manifest: Provider<RegularFile>,
    ) {
        val target = kotlinCompilation.target
        val project = target.project
        if (
            project.overdubMode.get() != OverdubMode.HOST ||
                !overdub.release.isPresent ||
                !overdub.sceneMain.isPresent
        )
            return
        val suffix = target.name.replaceFirstChar(Char::uppercase)
        val build = project.layout.buildDirectory
        if (target.platformType == KotlinPlatformType.jvm) {
            val classes = kotlinCompilation.output.allOutputs
            val dependencies = kotlinCompilation.runtimeDependencyFiles
            project.tasks.register("overdubScene$suffix", PrepareScene::class.java) {
                group = "overdub"
                description = "Prepare a desktop fixture for overdub dev --tools"
                entry.set(overdub.sceneMain)
                this.manifest.set(manifest)
                runtime.from(classes, dependencies)
                descriptor.set(build.file("overdub/installed/${target.name}.scene"))
                outputs.upToDateWhen { false }
            }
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
        val mode = project.overdubMode.get()
        val isApp = module.isEmpty()
        fun option(name: String, value: String) = add(SubpluginOption(name, value))
        option("mode", mode.name.lowercase())
        option("host", GenerateOverdubSources.hostName(module))
        val full = project.providers.gradleProperty("overdub.full").orNull.toBoolean()
        if (isApp && !full) {
            val storage = if (overdub.embedInventory.get()) "embed" else "external"
            option("universal", "$storage ${project.path}/$target")
        }
        if (!isApp) option("part", project.path)
        overdub.keep.orNull?.let { option("keep", it) }
        if (mode != OverdubMode.HOST) option("out", output.file(updateName(isApp)).asFile.path)
        if (mode == OverdubMode.PATCH || mode == OverdubMode.DEV) {
            if (isApp) option("label", releaseOf(project, overdub).get())
            option("report", output.file(CheckUpdate.REPORT).asFile.path)
            if (mode == OverdubMode.DEV)
                option("refreshed", refreshed(project, target).get().asFile.path)
            // Hot reload shows them as errors of the compiler.
            if (isApp && mode == OverdubMode.PATCH)
                option("refused", output.file(CheckUpdate.REFUSED).asFile.path)
            if (isApp && full) option("full", "1")
        }
    }

    /** Not an output of a task: Gradle would delete it together with the last update. */
    private fun refreshed(project: Project, target: String): Provider<RegularFile> =
        project.layout.buildDirectory.file("overdub/refreshed/$target.txt")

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
    private fun moveJar(target: KotlinTarget, kind: String) {
        val folder = target.project.layout.buildDirectory.dir("overdub/libs/$kind")
        target.project.tasks
            .withType(Jar::class.java)
            .matching { it.name == target.artifactsTaskName }
            .configureEach { destinationDirectory.set(folder) }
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
        if (compilation.platformType == KotlinPlatformType.androidJvm) files.from(androidFiles)
        return files
    }

    internal companion object {
        const val PREPARED = "generated/compose/resourceGenerator/preparedResources"
        const val GROUP = "at.quickme.overdub"
        const val SURFACE_ID = "at.quickme.overdub.surface"
        const val COMPOSE_ID = "androidx.compose.compiler.plugins.kotlin"
        /**
         * They write code that Overdub has to see. The one for serialization also copies the start
         * of a class into another constructor, and must copy the original. Kotlin ignores those
         * that are not applied.
         */
        private val BEFORE =
            listOf(
                "org.jetbrains.kotlinx.serialization",
                "org.jetbrains.kotlin.parcelize",
                "dev.zacsweers.metro.compiler",
            )
        private val COMPILERS by lazy {
            GenerateOverdubSources.resource("overdub-compilers.txt").trim().lines().associate {
                it.substringBefore('=') to it.substringAfter('=')
            }
        }
        val VERSION: String by lazy {
            GenerateOverdubSources.resource("overdub-version.txt").trim()
        }
    }
}
