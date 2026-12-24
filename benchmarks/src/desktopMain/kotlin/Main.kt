import at.quickme.overdub.Overdub
import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import java.io.File
import kotlin.time.measureTime

/** See run.py. */
fun main(arguments: Array<String>) {
    val command = arguments.first()
    val rest = arguments.drop(1)
    when (command) {
        "speed" -> {
            rest.firstOrNull()?.let {
                Overdub.install(Overdub.parse(File(it).readBytes(), OverdubApp))
            }
            speed(::println)
        }
        "open" -> open(File(rest[0]).readBytes(), rest[1], ::println)
        "start" -> {
            val time = measureTime { Updates.start("build/files", rest[0], OverdubApp) }
            println("start ${Overdub.active?.label} ${time.inWholeMicroseconds / 1e3} ms")
            Updates.worked()
        }
        "download" -> {
            Updates.start("build/files", rest[0], OverdubApp)
            var isNew = false
            val time = measureTime { isNew = Updates.download(rest[1]) }
            println("download $isNew ${time.inWholeMicroseconds / 1e3} ms")
        }
        "watch" -> watch(rest[0])
    }
}
