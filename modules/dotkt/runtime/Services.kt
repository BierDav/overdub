@file:OptIn(ExperimentalUnsignedTypes::class)

package at.quickme.overdub

import Overdub.Clr.Services
import Overdub.Clr.Storage

internal actual val PLATFORM: String = "clr"
internal actual val UNCAUGHT_ENDS_APP: Boolean = true

internal actual fun placesOf(exception: Throwable): List<String> = Services.Places(exception).toList()

internal actual fun onCrash(note: (Throwable) -> Unit) {
    Services.OnCrash { error -> note(error) }
}

internal actual fun digest(bytes: ByteArray): String = Services.Digest(bytes.asUByteArray())

internal actual fun inBackground(work: () -> Unit) {
    Services.InBackground { work() }
}

internal actual fun ask(url: String, body: ByteArray?, tag: String?): Answer? {
    val reply = Services.Ask(url, body?.asUByteArray(), tag) ?: return null
    return Answer(reply.Status, reply.Body.asByteArray(), reply.Tag)
}

internal actual fun verify(
    parts: List<ByteArray>,
    signature: ByteArray,
    publicKey: ByteArray,
): Boolean =
    parts.size == 2 && Services.Verify(
        parts[0].asUByteArray(),
        parts[1].asUByteArray(),
        signature.asUByteArray(),
        publicKey.asUByteArray(),
    )

internal actual class Folder actual constructor(path: String) {
    private val storage = Storage(path)

    actual fun read(name: String): ByteArray? =
        try {
            storage.Read(name)?.asByteArray()
        } catch (_: System.IO.IOException) {
            throw Unreadable(name)
        } catch (_: System.UnauthorizedAccessException) {
            throw Unreadable(name)
        }

    actual fun write(name: String, content: ByteArray): Boolean = storage.Write(name, content.asUByteArray())
    actual fun delete(name: String) { storage.Delete(name) }
    actual fun names(): List<String> = storage.Names().toList()
    actual fun placeOf(name: String): String = storage.Place(name)
}
