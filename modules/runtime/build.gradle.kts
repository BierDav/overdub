plugins {
    alias(libs.plugins.kotlin.multiplatform)
    id("overdub.kotlin")
    id("overdub.publish")
}

description = "Interpreter and loader of Overdub updates"

kotlin {
    jvm()
    val native = listOf(iosArm64(), iosSimulatorArm64(), macosArm64())
    for (target in native) {
        target.compilations["main"].cinterops.create("stack") {
            defFile(project.file("src/nativeInterop/stack.def"))
        }
    }
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }

    sourceSets.commonTest.dependencies { implementation(kotlin("test")) }
}
