package at.quickme.overdub.gradle

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyStore
import java.util.Collections
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** What the command line asks a deployment server, with HTTPS because the plugin insists on it. */
internal class TrackServer(
    folder: File,
    private val releases: Map<String, ByteArray> = emptyMap(),
) : AutoCloseable {
    class Request(val path: String, val body: ByteArray)

    val asked: MutableList<Request> = Collections.synchronizedList(ArrayList())
    private val store = File(folder.apply { mkdirs() }, "localhost.p12")

    /** For the `OVERDUB_OPTS` of the command line. Gradle would take `JAVA_OPTS` as well. */
    val trust = "-Djavax.net.ssl.trustStore=$store -Djavax.net.ssl.trustStorePassword=$PASSWORD"
    private val server: HttpsServer

    init {
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val certificate =
            "-genkeypair -alias a -keyalg EC -dname CN=localhost -ext san=dns:localhost -storepass $PASSWORD"
        val made =
            ProcessBuilder(listOf(keytool) + certificate.split(' ') + listOf("-keystore", "$store"))
                .inheritIO()
                .start()
        check(made.waitFor() == 0)
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        val password = PASSWORD.toCharArray()
        keys.init(KeyStore.getInstance(store, password), password)
        val context = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, null, null) }
        server = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(context)
        server.createContext("/") { call ->
            val path = call.requestURI.toString()
            asked += Request(path, call.requestBody.readBytes())
            val answer =
                when {
                    call.requestHeaders.getFirst("Authorization") != "Bearer secret" -> null
                    path.startsWith("/shop/tracks/base") -> null
                    path == "/shop/releases" -> releases.keys.joinToString("\n").encodeToByteArray()
                    path.startsWith("/shop/releases/") -> releases[path.substringAfterLast('/')]
                    else -> "https://overdub.test/camera".encodeToByteArray()
                }
            if (answer == null) call.sendResponseHeaders(404, -1)
            else {
                call.sendResponseHeaders(200, answer.size.toLong())
                call.responseBody.write(answer)
            }
            call.close()
        }
        server.start()
    }

    val address = "https://localhost:${server.address.port}"

    override fun close() = server.stop(0)

    private companion object {
        const val PASSWORD = "password"
    }
}
