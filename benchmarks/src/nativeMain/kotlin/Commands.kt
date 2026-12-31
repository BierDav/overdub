import at.quickme.overdub.Overdub
import at.quickme.overdub.UpdateEvent
import at.quickme.overdub.Updates
import at.quickme.overdub.app.OverdubApp
import kotlin.time.measureTime

/** The commands of run.py. [file] finds an update, [files] is a folder that stays. */
fun execute(
    arguments: List<String>,
    files: String,
    file: (String) -> ByteArray?,
    print: (String) -> Unit,
) {
    val rest = arguments.drop(1)
    fun update(i: Int) = checkNotNull(file(rest[i])) { "no file ${rest[i]}" }
    when (arguments.firstOrNull()) {
        "speed" -> {
            if (rest.isNotEmpty()) Overdub.install(Overdub.parse(update(0), OverdubApp))
            speed(print)
        }
        "open" -> open(update(0), rest[1], print)
        "start" -> {
            val time = measureTime { start(files, rest[0], null) }
            print("start ${Overdub.active?.label} ${time.inWholeMicroseconds / 1e3} ms")
            if (rest.size > 1) print("accepted ${Updates.accept(update(1)).kind}")
            print("answer ${work.answer()}")
            Updates.confirm()
        }
        "download" -> {
            start(files, rest[0], rest[1])
            var isNew = false
            val time = measureTime { isNew = Updates.checkBlocking().kind == UpdateEvent.Kind.READY }
            print("download $isNew ${time.inWholeMicroseconds / 1e3} ms")
        }
        "watch" -> watch()
        else -> print("no command")
    }
}
