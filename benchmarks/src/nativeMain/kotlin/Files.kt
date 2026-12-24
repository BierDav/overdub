import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.SEEK_END
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
import platform.posix.rewind

@OptIn(ExperimentalForeignApi::class)
fun read(path: String): ByteArray? {
    val file = fopen(path, "rb") ?: return null
    fseek(file, 0, SEEK_END)
    val bytes = ByteArray(ftell(file).toInt())
    rewind(file)
    if (bytes.isNotEmpty()) bytes.usePinned { fread(it.addressOf(0), 1u, bytes.size.toULong(), file) }
    fclose(file)
    return bytes
}
