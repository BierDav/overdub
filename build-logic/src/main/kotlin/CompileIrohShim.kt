import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

/** Makes two libraries for Kotlin/Native: iroh itself, and its Swift code with our [shim]. */
@CacheableTask
abstract class CompileIrohShim : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val iroh: DirectoryProperty

    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val shim: RegularFileProperty

    /** The folder in `Iroh.xcframework`. */
    @get:Input abstract val slice: Property<String>

    @get:Input abstract val sdk: Property<String>

    /** Such as `arm64-apple-ios17.5`. */
    @get:Input abstract val target: Property<String>

    /** The version of the one for Swift, so that another Xcode compiles it again. */
    @get:Input abstract val compiler: Property<String>

    @get:OutputDirectory abstract val output: DirectoryProperty

    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun compile() {
        val iroh = iroh.get().asFile
        val slice = iroh.resolve("Iroh.xcframework/${slice.get()}")
        val output = output.get().asFile
        run(
            "xcrun", "--sdk", sdk.get(), "swiftc", "-swift-version", "5", "-O",
            "-whole-module-optimization", "-parse-as-library", "-suppress-warnings",
            "-target", target.get(), "-module-name", "OverdubIroh", "-I", "$slice/Headers",
            "-emit-library", "-static", "-o", "$output/$SHIM",
            "$iroh/IrohLib.swift", shim.get().asFile.path,
        )
        val library = slice.resolve(LIBRARY)
        // The one for the Simulator is also for Macs with an Intel processor.
        if ("x86_64" in slice.name) run("xcrun", "lipo", "$library", "-thin", "arm64", "-output", "$output/$LIBRARY")
        else library.copyTo(output.resolve(LIBRARY), overwrite = true)
    }

    private fun run(vararg command: String) {
        exec.exec { commandLine(*command) }
    }

    companion object {
        const val SHIM = "liboverdub_iroh.a"
        const val LIBRARY = "libiroh_ffi.a"
    }
}
