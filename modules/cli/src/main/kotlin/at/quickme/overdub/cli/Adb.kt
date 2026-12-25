package at.quickme.overdub.cli

import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Leads the [port] of every Android device to this computer, also of those that are plugged in
 * later or again. An app on it then needs no network to find [Cables].
 */
internal class Adb(
    private val program: File,
    private val port: Int,
    private val log: (String) -> Unit,
) {
    /** The same variable as for `adb` itself: the only device to use. */
    private val only: String? = System.getenv("ANDROID_SERIAL")?.ifEmpty { null }
    private var ready = emptySet<String>()

    fun start() {
        thread(isDaemon = true, name = "adb") {
            while (true) {
                try {
                    follow()
                } catch (_: IOException) {
                    // somebody has stopped the server of adb
                }
                ready = emptySet()
                Thread.sleep(RETRY)
            }
        }
    }

    /** `adb` prints the whole list after every change, behind its length. */
    private fun follow() {
        val process = ProcessBuilder(program.path, "track-devices").start()
        Runtime.getRuntime().addShutdownHook(thread(start = false) { process.destroy() })
        DataInputStream(process.inputStream.buffered()).use { input ->
            while (true) {
                val size = ByteArray(LENGTH).also(input::readFully).decodeToString().toInt(HEX)
                val devices =
                    devicesIn(ByteArray(size).also(input::readFully).decodeToString())
                        .filter { only == null || it == only }
                        .toSet()
                // A device forgets it with the cable. For the others it is there already.
                ready = ready intersect devices
                for (device in devices - ready) if (reverse(device)) {
                    ready = ready + device
                    log("$device is connected with adb")
                }
            }
        }
    }

    private fun reverse(device: String): Boolean {
        val process =
            ProcessBuilder(program.path, "-s", device, "reverse", "tcp:$port", "tcp:$port")
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
        if (!process.waitFor(PATIENCE, TimeUnit.SECONDS)) process.destroy()
        else return process.exitValue() == 0
        return false
    }

    companion object {
        private const val LENGTH = 4
        private const val HEX = 16
        private const val RETRY = 2_000L
        private const val PATIENCE = 10L

        /** Without those that are off or have not allowed this computer yet. */
        fun devicesIn(list: String): List<String> =
            list.lines().map { it.split('\t') }.filter { it.getOrNull(1) == "device" }.map { it[0] }

        /** Where Android Studio and Gradle look for it as well. Null without the Android SDK. */
        fun find(project: File, environment: Map<String, String> = System.getenv()): File? {
            val local = Properties()
            File(project, "local.properties").takeIf { it.exists() }?.reader()?.use(local::load)
            val home = System.getProperty("user.home")
            val sdks =
                listOf(
                    local.getProperty("sdk.dir"),
                    environment["ANDROID_HOME"],
                    environment["ANDROID_SDK_ROOT"],
                    "$home/Library/Android/sdk",
                    "$home/Android/Sdk",
                    environment["LOCALAPPDATA"]?.let { "$it/Android/Sdk" },
                )
            val folders =
                sdks.filterNotNull().map { File(it, "platform-tools") } +
                    environment["PATH"].orEmpty().split(File.pathSeparator).map(::File)
            return folders
                .flatMap { listOf(File(it, "adb"), File(it, "adb.exe")) }
                .firstOrNull { it.isFile && it.canExecute() }
        }
    }
}
