import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
    `maven-publish`
}

kotlin {
    jvm { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }
    val native = listOf(iosArm64(), iosSimulatorArm64(), macosArm64())
    for (target in native) {
        target.compilations["main"].cinterops.create("stack") {
            defFile(project.file("src/nativeInterop/stack.def"))
        }
    }
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }
}
