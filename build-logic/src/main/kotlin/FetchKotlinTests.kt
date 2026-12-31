import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/** Fetches only the test programs from Kotlin's repository, at the version this build uses. */
@CacheableTask
abstract class FetchKotlinTests : DefaultTask() {
    @get:Input abstract val version: Property<String>

    @get:OutputDirectory abstract val directory: DirectoryProperty

    @get:Inject abstract val exec: ExecOperations

    @get:Inject abstract val files: FileSystemOperations

    @TaskAction
    fun fetch() {
        val root = directory.get().asFile
        files.delete { delete(root) }
        git("clone", "--quiet", "--depth=1", "--filter=blob:none", "--sparse",
            "--branch=v${version.get()}", "-c", "advice.detachedHead=false", REPOSITORY, root.path)
        git("-C", root.path, "sparse-checkout", "set", PROGRAMS, INLINE, HELPERS)
        files.delete { delete(root.resolve(".git")) }
    }

    private fun git(vararg arguments: String) {
        exec.exec { commandLine("git", *arguments) }
    }

    companion object {
        const val PROGRAMS = "compiler/testData/codegen/box"
        /** Most of them consist of a module with an inline function and one that calls it. */
        const val INLINE = "compiler/testData/codegen/boxInline"
        const val HELPERS = "compiler/testData/diagnostics/helpers/coroutines"
        private const val REPOSITORY = "https://github.com/JetBrains/kotlin.git"
    }
}
