package at.quickme.overdub.cli

import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class AdbTest {
    private val dir = kotlin.io.path.createTempDirectory("overdub-adb").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    @Test
    fun `only devices that let us in count`() {
        val list =
            "66121FDK\tdevice\nemulator-5554\toffline\nR3CY\tunauthorized\n10.0.0.2:5555\tdevice\n"
        assertEquals(listOf("66121FDK", "10.0.0.2:5555"), Adb.devicesIn(list))
        assertEquals(emptyList(), Adb.devicesIn(""))
    }

    @Test
    fun `the project says first where the SDK is`() {
        fun sdk(name: String) =
            File(dir, name).also {
                val program = File(it, "platform-tools/adb")
                program.parentFile.mkdirs()
                program.writeText("")
                program.setExecutable(true)
            }
        val environment = mapOf("ANDROID_HOME" to sdk("environment").path)
        val project = File(dir, "app").apply { mkdirs() }
        assertEquals(
            File(dir, "environment/platform-tools/adb"),
            Adb.find(project, environment),
        )
        File(project, "local.properties").writeText("sdk.dir=${sdk("project").path}\n")
        assertEquals(File(dir, "project/platform-tools/adb"), Adb.find(project, environment))
    }
}
