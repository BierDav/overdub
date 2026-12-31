package at.quickme.overdub.server

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals

/** The key that Android would know the shop by. Its password is `password` and its alias `app`. */
internal val testKeystore: ByteArray by lazy {
    val file = Files.createTempDirectory("overdub-key").resolve("app.p12")
    val keytool = Path.of(System.getProperty("java.home"), "bin", "keytool")
    val made =
        ProcessBuilder(
                listOf(keytool.toString(), "-genkeypair", "-keystore", file.toString()) +
                    "-storepass password -alias app -keyalg EC -groupname secp256r1".split(' ') +
                    "-dname CN=shop -validity 1000".split(' ')
            )
            .redirectErrorStream(true)
            .start()
    val output = made.inputStream.bufferedReader().readText()
    assertEquals(0, made.waitFor(), output)
    Files.readAllBytes(file)
}

/** With these keys in place of those in the file, see `make.sh` next to it. */
internal fun testApk(name: String, main: String, track: String): ByteArray {
    val out = ByteArrayOutputStream()
    val file = checkNotNull(TestServer::class.java.getResourceAsStream("/apk/$name.apk"))
    ZipInputStream(file).use { from ->
        ZipOutputStream(out).use { to ->
            while (true) {
                val entry = from.nextEntry ?: break
                var bytes = from.readAllBytes()
                // the text is in the file with one or with two bytes for a character
                for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE)) {
                    fun replace(old: Char, new: String) {
                        bytes =
                            bytes.replaced(
                                "$old".repeat(88).toByteArray(charset),
                                new.toByteArray(charset),
                            )
                    }
                    replace('M', main)
                    replace('T', track)
                }
                // the same bytes each time, also a second later
                to.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                to.write(bytes)
            }
        }
    }
    return out.toByteArray()
}

private fun ByteArray.replaced(old: ByteArray, new: ByteArray): ByteArray =
    toString(Charsets.ISO_8859_1)
        .replace(old.toString(Charsets.ISO_8859_1), new.toString(Charsets.ISO_8859_1))
        .toByteArray(Charsets.ISO_8859_1)
