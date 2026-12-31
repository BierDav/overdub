import at.quickme.overdub.Overdub
import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.app.OverdubApp
import kotlin.time.TimeSource

/** As an app does it, but without a check that nobody has asked for. */
fun start(files: String, key: String, server: String?) =
    OverdubApp.start(files, listOf(key), server, checkNow = false)

/** What an update adds to the start of the app. Only the first call in a process is honest. */
fun open(update: ByteArray, key: String, print: (String) -> Unit) {
    val start = TimeSource.Monotonic.markNow()
    check(SignedUpdate.of(update).isFrom(key))
    val verified = start.elapsedNow()
    val module = Overdub.parse(SignedUpdate.of(update).payload, OverdubApp)
    val parsed = start.elapsedNow()
    Overdub.install(module)
    val installed = start.elapsedNow()
    fun ms(d: kotlin.time.Duration) = d.inWholeMicroseconds / 1e3
    print(
        "open bytes ${update.size} functions ${module.fns.size} verify ${ms(verified)} " +
            "parse ${ms(parsed - verified)} install ${ms(installed - parsed)} ms"
    )
}
