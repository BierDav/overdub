package at.quickme.overdub.dev

/** Additional feedback for a development UI. A null fraction means no total is available. */
data class DevActivity(
    val phase: DevPhase,
    val fraction: Float? = null,
    val reason: String? = null,
    val build: DevBuild? = null,
    val downloadingPieces: Boolean = false,
)

/** Host clock durations in milliseconds. There is no clock synchronization requirement. */
data class DevBuild(val id: Long, val stage: BuildStage, val elapsedMs: Long, val expectedMs: Long)

enum class BuildStage {
    PREPARE,
    COMPILE,
    PACKAGE,
}

enum class DevPhase {
    OFF,
    CONNECTING,
    WAITING,
    BUILDING,
    BUILD_FAILED,
    DOWNLOADING,
    LINKING,
    APPLYING,
    APPLIED,
    RESTARTED,
    LIVE,
    PAUSED,
    DISCONNECTED,
    NEEDS_BUILD,
    REFUSED,
    UNAVAILABLE,
    RESTORED,
    BASE_RESTORED,
    CRASHED,
}

/** The optional reply header can span reads. An older host sends ordinary patch bytes. */
internal class DevTransfer(val report: suspend (DevActivity) -> Unit) {
    var state = "-"
        private set

    var build: DevBuild? = null
        private set

    private var header = ByteArray(0)
    private var length = 0
    private var received = 0
    private var reading = true

    fun begin() {
        header = ByteArray(0)
        build = null
        length = 0
        received = 0
        reading = true
    }

    suspend fun read(chunk: ByteArray) {
        received += chunk.size
        if (reading) {
            val prefix = header + chunk.copyOf(minOf(chunk.size, HEADER_LIMIT - header.size))
            val end = prefix.indexOf(10)
            reading = end < 0 && prefix.size < HEADER_LIMIT
            if (reading) {
                header = prefix
                return
            }
            header = ByteArray(0)
            if (end < 0) return
            val parts = prefix.decodeToString(0, end).split(' ')
            if (parts.size != 5 || parts.first() != "ui/2") return
            length = parts[2].toIntOrNull()?.takeIf { it >= 0 } ?: return
            header = prefix.copyOf(end + 1)
            state = parts[1]
            build = timing(parts)
        }
        if (length > 0) {
            val fraction = ((received - header.size).toFloat() / length).coerceIn(0f, 1f)
            report(DevActivity(DevPhase.DOWNLOADING, fraction))
        }
    }

    private fun timing(parts: List<String>): DevBuild? {
        val fields = state.split(':')
        if (fields.size != 3 || fields[0] != "building") return null
        val id = fields[1].toLongOrNull() ?: return null
        val stage =
            when (fields[2]) {
                "prepare" -> BuildStage.PREPARE
                "compile" -> BuildStage.COMPILE
                "package" -> BuildStage.PACKAGE
                else -> return null
            }
        val elapsed = parts[3].toLongOrNull()?.takeIf { it in 0..86_400_000L } ?: return null
        val expected = parts[4].toLongOrNull()?.takeIf { it in 200..600_000L } ?: return null
        return DevBuild(id, stage, elapsed, expected)
    }

    fun payload(bytes: ByteArray): ByteArray? {
        if (reading || header.isEmpty()) {
            // A previous host may have reported a build phase before an older one took over.
            state = "-"
            if (bytes.size >= 5 && bytes.decodeToString(0, 5) == "ui/2 ") return null
            return bytes
        }
        if (bytes.size - header.size != length) return null
        return bytes.copyOfRange(header.size, bytes.size)
    }

    private companion object {
        const val HEADER_LIMIT = 64
    }
}
