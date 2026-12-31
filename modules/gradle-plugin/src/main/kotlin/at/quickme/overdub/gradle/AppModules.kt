package at.quickme.overdub.gradle

import java.io.File
import java.security.MessageDigest
import org.gradle.api.Action
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedArtifactResult
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.attributes.Attribute
import org.gradle.api.attributes.AttributeContainer
import org.gradle.api.attributes.Usage
import org.gradle.api.file.Directory
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.jetbrains.kotlin.gradle.plugin.KotlinCompilation

/**
 * The modules of a build that use the plugin. An app has one that starts it, with `overdub {
 * release = … }`, and any number of others that its updates can change as well.
 *
 * Every module can load the plugin in a class loader of its own, so what they share consists only
 * of classes from Java and Gradle.
 */
internal class AppModules(private val project: Project) {
    /** Paths of the modules that do not start an app. */
    private val parts: MutableSet<String> = shared("overdub.parts") { mutableSetOf() }

    /** Paths of those that do, with the folder of the release that updates are made for. */
    private val apps: MutableMap<String, Provider<Directory>> =
        shared("overdub.apps") { mutableMapOf() }

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> shared(name: String, create: () -> T): T {
        val all = project.rootProject.extensions.extraProperties
        if (!all.has(name)) all.set(name, create())
        return all.get(name) as T
    }

    val hasApp
        get() = apps.isNotEmpty()

    fun addPart() {
        // An included build does not know the apps that use it, so its modules are libraries.
        if (project.gradle.parent == null) parts.add(project.path)
    }

    fun addApp(release: Provider<Directory>) {
        apps[project.path] = release
    }

    /** Only with the names: the configuration cache cannot keep the project. */
    val isPart: (ComponentIdentifier) -> Boolean = parts.let { all ->
        { it is ProjectComponentIdentifier && it.build.buildPath == ":" && it.projectPath in all }
    }

    /**
     * What the release of the app has of this module. The file does not exist if it has nothing.
     */
    fun installed(target: String): Provider<RegularFile> {
        val wanted = project.providers.gradleProperty("overdub.app")
        val file = "${folderOf(project.path)}/$target.manifest"
        return project.provider {
            val app = wanted.orNull
            val found =
                apps
                    .filterKeys { app == null || it == app }
                    .mapValues { it.value.get().file(file) }
                    .filterValues { it.asFile.exists() }
            val builds = found.values.map { it.asFile.useLines { lines -> lines.first() } }
            if (builds.distinct().size > 1)
                throw GradleException(
                    "Overdub: ${project.path} is in the releases of ${found.keys.joinToString()}. " +
                        "Say with -Poverdub.app=${found.keys.first()} which app the update is for."
                )
            found.values.firstOrNull()
                ?: project.layout.projectDirectory.file("overdub/not-in-the-release")
        }
    }

    /** Offers [file] to the modules that use this one, next to its classes. */
    fun offer(
        compilation: KotlinCompilation<*>,
        file: Provider<RegularFile>,
        compare: Provider<DevCompare>?,
    ) = offer(compilation, file, compare ?: compilation.compileTaskProvider, "Elements", USAGE)

    /** Tells an app of another build that this module starts one, too. */
    fun offerStart(compilation: KotlinCompilation<*>, file: Provider<RegularFile>) {
        if (project.gradle.parent != null)
            offer(compilation, file, compilation.compileTaskProvider, "Start", START)
    }

    private fun offer(
        compilation: KotlinCompilation<*>,
        file: Provider<RegularFile>,
        task: Any,
        suffix: String,
        usage: String,
    ) {
        val target = compilation.target
        val name = target.name.replaceFirstChar(Char::uppercase)
        project.configurations.consumable("overdub$name$suffix") {
            // the same as for the classes, so that Gradle also picks the same target
            val classes = project.configurations.getByName(target.apiElementsConfigurationName)
            attributes {
                for (key in classes.attributes.keySet()) copy(key, classes.attributes)
                attribute(Usage.USAGE_ATTRIBUTE, project.objects.named(Usage::class.java, usage))
            }
            outgoing.artifact(file) { builtBy(task) }
        }
    }

    private fun <T : Any> AttributeContainer.copy(key: Attribute<T>, from: AttributeContainer) {
        from.getAttribute(key)?.let { attribute(key, it) }
    }

    /** What the modules behind [compilation] offer, by path. */
    fun usedBy(compilation: KotlinCompilation<*>): Provider<Map<String, File>> =
        offered(runtimeOf(compilation)).map(::byPath)

    /** The same for `compileOnly(project(…))`: another module has to put these into the app. */
    fun onlyToCompile(compilation: KotlinCompilation<*>): Provider<Map<String, File>> =
        offered(compilation.compileDependencyConfigurationName).zip(usedBy(compilation)) { all, used
            ->
            byPath(all) - used.keys
        }

    private fun offered(
        configuration: String,
        name: String = USAGE,
        isWanted: (ComponentIdentifier) -> Boolean = isPart,
    ): Provider<Set<ResolvedArtifactResult>> {
        val usage = project.objects.named(Usage::class.java, name)
        return project.configurations.named(configuration).flatMap {
            it.incoming
                .artifactView {
                    withVariantReselection()
                    componentFilter(isWanted)
                    // Gradle forgets what the app asked for. A module can have more targets.
                    val wanted = it.attributes
                    for (key in wanted.keySet()) attributes.copy(key, wanted)
                    attributes.attribute(Usage.USAGE_ATTRIBUTE, usage)
                }
                .artifacts
                .resolvedArtifacts
        }
    }

    /**
     * Modules and libraries without the plugin that use one with it. The app contains them as they
     * were compiled for the store.
     *
     * Gradle does not say here which of them use one with `compileOnly`. The compiler plugin finds
     * these in their classes, see [WriteModules].
     */
    fun users(compilation: KotlinCompilation<*>): Provider<Map<String, List<String>>> =
        project.configurations.named(runtimeOf(compilation)).flatMap { configuration ->
            configuration.incoming.resolutionResult.rootComponent.map { root ->
                val users = sortedMapOf<String, MutableList<String>>()
                val all = allOf(root)
                // most apps: nothing to look for behind hundreds of libraries
                if (all.none { it != root && isPart(it.id) }) return@map emptyMap()
                // it can also see one through `api` of another
                for (component in all) if (component != root && !isPart(component.id))
                    for (used in allOf(component)) if (isPart(used.id))
                        users
                            .getOrPut((used.id as ProjectComponentIdentifier).projectPath) {
                                mutableListOf()
                            }
                            .add(component.id.displayName)
                users.mapValues { it.value.sorted().distinct() }
            }
        }

    /** Modules in the app of this one that also have a release, so that they count as apps. */
    fun otherStarters(compilation: KotlinCompilation<*>): Provider<List<String>> =
        project.configurations.named(runtimeOf(compilation)).flatMap { configuration ->
            configuration.incoming.resolutionResult.rootComponent.map { root ->
                (allOf(root) - root)
                    .map { it.id }
                    .filterIsInstance<ProjectComponentIdentifier>()
                    .filter { it.build.buildPath == ":" && it.projectPath in apps }
                    .map { it.projectPath }
                    .sorted()
            }
        }

    /**
     * The same for those of included builds. A provider of its own: together with the one above it
     * could not go into the configuration cache.
     */
    fun startersOfOthers(compilation: KotlinCompilation<*>): Provider<List<String>> =
        offered(runtimeOf(compilation), START) {
                it is ProjectComponentIdentifier && it.build.buildPath != ":"
            }
            .map { all ->
                all
                    // a module without such a variant gives another one
                    .filter { it.file.extension == "manifest" }
                    .map { it.id.componentIdentifier.displayName.substringAfter('\'').dropLast(1) }
                    .distinct()
                    .sorted()
            }

    internal companion object {
        private const val USAGE = "overdub-data"
        private const val START = "overdub-start"

        private fun byPath(all: Set<ResolvedArtifactResult>): Map<String, File> = all.associate {
            (it.id.componentIdentifier as ProjectComponentIdentifier).projectPath to it.file
        }

        /** Native targets have no runtime libraries of their own. */
        fun runtimeOf(compilation: KotlinCompilation<*>) =
            compilation.runtimeDependencyConfigurationName
                ?: compilation.compileDependencyConfigurationName

        /** Where a release keeps the files of the module [path]. */
        fun folderOf(path: String) = path.removePrefix(":").replace(':', '/')

        /** A name for the module [path] that is allowed in a package. */
        fun packageOf(path: String): String {
            val plain = path.removePrefix(":")
            val name = plain.replace(Regex("[^A-Za-z0-9]"), "_")
            if (name == plain) return "module_$name"
            val digest = MessageDigest.getInstance("SHA-256").digest(plain.toByteArray())
            return "module_${name}_" + digest.take(3).joinToString("") { "%02x".format(it) }
        }

        fun allOf(root: ResolvedComponentResult): Set<ResolvedComponentResult> {
            val seen = LinkedHashSet<ResolvedComponentResult>()
            val open = ArrayDeque(listOf(root))
            while (open.isNotEmpty()) {
                val component = open.removeFirst()
                if (seen.add(component)) open.addAll(component.uses())
            }
            return seen
        }

        private fun ResolvedComponentResult.uses() =
            dependencies.filterIsInstance<ResolvedDependencyResult>().map { it.selected }
    }
}

/** Tells the compiler plugin where the data of the other modules is. */
internal class WriteModules(
    private val file: Provider<RegularFile>,
    private val modules: Provider<Map<String, File>>,
    private val compileOnly: Provider<Map<String, File>>,
    private val users: Provider<Map<String, List<String>>>,
    private val libraries: Provider<List<Library>>,
) : Action<Task> {
    override fun execute(task: Task) {
        val out = file.get().asFile
        out.parentFile.mkdirs()
        val lines =
            modules.get().toSortedMap().map { (path, data) ->
                // Kotlin skips targets that this computer cannot build
                "${data.path}\t${users.get()[path].orEmpty().joinToString(",")}\n"
            } + compileOnly.get().toSortedMap().map { (_, data) -> "${data.path}\t\tcompileOnly\n" }
        val compiled =
            if (lines.isEmpty()) emptyList()
            else
                libraries.get().mapNotNull { library ->
                    library.file?.let { "${it.path}\t${library.name}\tclasses\n" }
                }
        out.writeText((lines + compiled).joinToString(""))
    }
}

/** With a release in a second module, that one would be a library for the app: never in updates. */
internal class CheckStarter(
    private val app: String,
    private val here: Provider<List<String>>,
    private val inOtherBuilds: Provider<List<String>>,
) : Action<Task> {
    override fun execute(task: Task) {
        val all = (here.get() + inOtherBuilds.get()).ifEmpty { null } ?: return
        throw GradleException(
            "Overdub: '$app' and ${all.joinToString(" and ") { "'$it'" }} both have overdub { " +
                "release = … }, but '$app' uses the other. Set it only in the module that starts " +
                "the app. If a convention plugin does it, take the line out of that. A module of " +
                "an included build can set it only if `gradle.parent` is null."
        )
    }
}
