package at.quickme.overdub.server

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The other side of messages, such as a chat. */
internal class Hook : AutoCloseable {
    /** What it has taken. */
    val got = CopyOnWriteArrayList<JsonObject>()

    /** Of all requests, also of those that it has refused. */
    val paths = CopyOnWriteArrayList<String>()

    /** What it answers with, and what it does before. */
    var status = 200
    var before = {}

    private val server =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange ->
                paths += exchange.requestURI.path
                before()
                val body = exchange.requestBody.reader().readText()
                val isJson = exchange.requestHeaders.getFirst("Content-Type") == "application/json"
                if (status == 200 && isJson) got += Json.parseToJsonElement(body).jsonObject
                if (status / 100 == 3) exchange.responseHeaders.add("Location", "$origin/other")
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            }
            start()
        }
    val port
        get() = server.address.port

    val origin: String
        get() = "http://localhost:$port"

    /** With a secret in it, like those of real chats. */
    val address = "$origin/hooks/T0P-S3CRET"

    /** Of one field in all that has arrived. */
    fun all(field: String) = got.map { it[field]?.jsonPrimitive?.content }

    override fun close() = server.stop(0)
}
