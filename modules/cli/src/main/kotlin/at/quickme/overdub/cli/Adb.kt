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
    /** The only device to use, from the same variable as for `adb` itself. */
    private val only: String? = System.getenv("ANDROID_SERIAL")?.ifEmpty { null },
    private val log: (String) -> Unit,
) {
    @Volatile private var process: Process? = null

    /** Those that [log] has told about already, and whether they are connected. */
    private var told = emptyMap<String, Boolean>()

    fun start() {
        Runtime.getRuntime().addShutdownHook(thread(start = false) { process?.destroy() })
        thread(isDaemon = true, name = "adb") {
            while (true) {
                try {
                    follow()
                } catch (_: IOException) {
                    // somebody has stopped the server of adb
                }
                process?.destroy()
                Thread.sleep(RETRY)
            }
        }
    }

    /**
     * `adb` prints the whole list after every change, behind its length. This ends when a device
     * does not take the port, to try it again with all of them.
     */
    private fun follow() {
        val process = ProcessBuilder(program.path, "track-devices").start().also { process = it }
        var ready = emptySet<String>()
        DataInputStream(process.inputStream.buffered()).use { input ->
            while (true) {
                val size = ByteArray(LENGTH).also(input::readFully).decodeToString().toInt(HEX)
                val devices =
                    devicesIn(ByteArray(size).also(input::readFully).decodeToString())
                        .filter { only == null || it == only }
                        .toSet()
                // A device forgets it with the cable. For the others it is there already.
                ready = ready intersect devices
                told = told.filterKeys { it in devices }
                for (device in devices - ready) if (reverse(device)) ready = ready + device
                for (device in devices) tell(device, device in ready)
                if (ready != devices) return
            }
        }
    }

    private fun tell(device: String, connected: Boolean) {
        if (told[device] == connected) return
        told = told + (device to connected)
        log(
            if (connected) "$device is connected with adb"
            else "$device does not take the port $port from adb, so it needs a network for now"
        )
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
