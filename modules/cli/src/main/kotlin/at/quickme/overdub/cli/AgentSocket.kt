package at.quickme.overdub.cli

import java.io.*
import java.net.*
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.*
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread
import kotlinx.serialization.json.*

/** A per-checkout rendezvous in the user's home, never in the supplied project. */
internal fun fingerprint(bytes: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

private fun address(root: File) =
    Path.of(
        System.getProperty("user.home"),
        ".overdub",
        "agents",
        fingerprint(root.canonicalPath.toByteArray()),
    )

internal fun privateFile(file: Path, bytes: ByteArray) {
    val dir = file.toAbsolutePath().parent
    if (Files.getFileStore(dir).supportsFileAttributeView("posix")) {
        Files.createFile(
            file,
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
        )
    } else {
        Files.createFile(file)
        val acl =
            Files.getFileAttributeView(file, AclFileAttributeView::class.java)
                ?: failAgent("private_files_unsupported")
        acl.acl =
            listOf(
                AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(acl.owner)
                    .setPermissions(java.util.EnumSet.allOf(AclEntryPermission::class.java))
                    .build()
            )
    }
    Files.newOutputStream(file, java.nio.file.LinkOption.NOFOLLOW_LINKS).use { it.write(bytes) }
}

internal fun DataInputStream.packet(limit: Int): JsonObject {
    val length = readInt()
    require(length in 1..limit)
    val bytes = ByteArray(length)
    readFully(bytes)
    return Json.parseToJsonElement(bytes.decodeToString()).jsonObject
}

internal fun DataOutputStream.packet(message: JsonObject) {
    val bytes = message.toString().encodeToByteArray()
    writeInt(bytes.size)
    write(bytes)
    flush()
}

private val local = InetAddress.getByName("127.0.0.1")
internal const val MAX_REPLY = 16 * 1024 * 1024
private const val MAX_REQUEST = 64 * 1024

/** Verify both halves before forwarding any request, even if a stale port has been reused. */
internal fun agentRequest(root: File, request: JsonObject): JsonObject {
    val info = Files.readAllLines(address(root))
    if (info.size != 3) return failure("offline")
    Socket().use { socket ->
        socket.connect(InetSocketAddress(local, info.first().toInt()), 2000)
        socket.soTimeout = 3000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        output.writeUTF(info[1])
        if (input.readUTF() != info[2]) return failure("offline")
        socket.soTimeout = 75_000
        if (request.toString().toByteArray().size > MAX_REQUEST) return failure("oversized")
        return try {
            output.packet(request)
            input.packet(MAX_REPLY)
        } catch (_: IOException) {
            failure("unknown_outcome").plusFields("requestId" to request.str("requestId"))
        }
    }
}

internal class AgentSocket(root: File, private val handle: (JsonObject) -> JsonObject) :
    AutoCloseable {
    private val path = address(root)
    private val server = ServerSocket(0, 32, local)
    private val clientKey = uid()
    private val serverKey = uid()
    private val slots = Semaphore(32)

    fun start() {
        Files.createDirectories(path.parent)
        // The dev endpoint has already acquired the exclusive port of this checkout.
        Files.deleteIfExists(path)
        privateFile(path, "${server.localPort}\n$clientKey\n$serverKey".toByteArray())
        thread(isDaemon = true, name = "agent accept") {
            while (!server.isClosed) {
                val socket =
                    try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                if (slots.tryAcquire())
                    thread(isDaemon = true, name = "agent request") {
                        try {
                            socket.use(::serve)
                        } catch (_: IOException) {
                            // A caller can stop reading at any time.
                        } finally {
                            slots.release()
                        }
                    }
                else socket.close()
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 3000
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        if (input.readUTF() != clientKey) return
        output.writeUTF(serverKey)
        val response =
            try {
                handle(input.packet(MAX_REQUEST))
            } catch (e: AgentFailure) {
                failure(e.code)
            } catch (_: IllegalArgumentException) {
                failure("invalid_arguments")
            } catch (_: Exception) {
                failure("unknown_outcome")
            }
        output.packet(response)
    }

    override fun close() {
        server.close()
        if (Files.exists(path) && Files.readAllLines(path).getOrNull(1) == clientKey)
            Files.deleteIfExists(path)
    }
}
