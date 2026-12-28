package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import kotlin.time.Duration
import kotlinx.serialization.json.*

internal fun uid() = UUID.randomUUID().toString()

internal fun obj(vararg fields: Pair<String, Any?>) = buildJsonObject {
    for ((name, value) in fields) when (value) {
        null -> Unit
        is Boolean -> put(name, value)
        is Number -> put(name, value)
        is JsonElement -> put(name, value)
        is String -> put(name, value)
        else -> error("unsupported field $name")
    }
}

internal fun JsonObject.str(name: String) = (get(name) as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.need(name: String) = str(name) ?: failAgent("missing_$name")

internal fun JsonObject.plusFields(vararg fields: Pair<String, Any?>) =
    JsonObject(this + obj(*fields))

internal fun strings(names: Collection<String>) = JsonArray(names.map { JsonPrimitive(it) })

internal fun failure(code: String) = obj("error" to code)

internal class AgentFailure(val code: String) : Exception(code)

internal fun failAgent(code: String): Nothing = throw AgentFailure(code)

internal class Agent : CliktCommand(name = "agent") {
    override fun help(context: Context) =
        "Inspect a paired development process or run an isolated scene. Requires overdub dev --tools. " +
            "Use list, revisions, events, pair, revoke, status, query NAME, wait, scene start|apply|stop, " +
            "claim, renew, release, snapshot, press, set-text, scroll or invoke NAME. Results are JSON."

    private val project by option().default(".")
    private val words by argument("COMMAND").multiple(required = true)
    private val session by option()
    private val revision by option()
    private val phase by option()
    private val after by option()
    private val fixture by option()
    private val snapshot by option()
    private val node by option()
    private val tag by option()
    private val text by option()
    private val dx by option()
    private val dy by option()
    private val args by option("--args", help = "JSON object for a named fixture action")
    private val control by option(help = "private lease file for scene mutations")
    private val png by option(help = "create this PNG alongside a snapshot")
    private val timeout by option().default("5s")
    private val settle by option().flag()
    private val requestId by option("--request-id")
    private val json by option(help = "compact JSON").flag()

    override fun run() {
        val result =
            try {
                execute()
            } catch (e: AgentFailure) {
                failure(e.code)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                failure("file_exists")
            } catch (_: IOException) {
                failure("local_io")
            } catch (_: IllegalArgumentException) {
                failure("invalid_arguments")
            }
        echo(
            if (json) result.toString()
            else Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), result)
        )
        if ("error" in result) throw ProgramResult(1)
    }

    private fun execute(): JsonObject {
        val first = words.first()
        val op = if (first == "scene") words.joinToString(" ") else first
        val named = first == "query" || first == "invoke"
        if (words.size != if (named || first == "scene") 2 else 1) failAgent("invalid_arguments")
        val duration = Duration.parse(timeout).inWholeMilliseconds
        require(duration in 1..60_000)
        val create = op == "scene start" || op == "claim"
        val payload = args?.let { Json.parseToJsonElement(it).jsonObject }
        val file = control?.let { Path.of(it) }
        val lease =
            when {
                create -> {
                    if (file == null) failAgent("missing_control")
                    uid().also { privateFile(file, it.toByteArray()) }
                }
                file != null -> {
                    require(
                        Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) &&
                            Files.size(file) == 36L
                    )
                    Files.readString(file)
                }
                else -> null
            }
        val request =
            obj(
                "op" to op,
                "name" to (if (named) words.last() else null),
                "session" to session,
                "revision" to revision,
                "phase" to phase,
                "after" to after,
                "fixture" to fixture,
                "snapshot" to snapshot,
                "node" to node,
                "tag" to tag,
                "text" to text,
                "dx" to dx,
                "dy" to dy,
                "args" to payload,
                "lease" to lease,
                "png" to (png != null),
                "timeout" to duration,
                "settle" to settle,
                "requestId" to (requestId ?: uid()),
            )
        val reply =
            try {
                agentRequest(File(project).canonicalFile, request)
            } catch (_: IOException) {
                failure("offline")
            }
        if (create && "error" in reply && reply.str("error") != "unknown_outcome")
            Files.deleteIfExists(checkNotNull(file))
        val encoded = reply.str("image") ?: return reply
        val path = Path.of(checkNotNull(png))
        privateFile(path, Base64.getDecoder().decode(encoded))
        return JsonObject(reply - "image").plusFields("png" to path.toString())
    }
}
