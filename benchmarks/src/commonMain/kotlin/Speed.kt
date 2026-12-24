import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.ComposeNode
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import app.App
import app.Shop1
import app.Shop1State
import app.shop1Products
import at.quickme.overdub.Overdub
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import work.Rows
import work.RowsContent
import work.arithmetic
import work.calls
import work.lists
import work.texts

/** Prints the best and the middle time of every workload, in microseconds. */
fun speed(print: (String) -> Unit) {
    print("speed ${if (Overdub.active == null) "native" else "interpreted"} best middle")
    fun show(name: String, times: List<Duration>) {
        val sorted = times.sorted()
        val (best, middle) = listOf(sorted.first(), sorted[sorted.size / 2])
        print("  $name ${best.inWholeNanoseconds / 1e3} ${middle.inWholeNanoseconds / 1e3}")
    }
    show("calls", measure { calls() })
    show("arithmetic", measure { arithmetic() })
    show("lists", measure { lists() })
    show("texts", measure { texts() })
    composition(::show)
    screen(::show)
}

private var sink = 0

private inline fun measure(work: () -> Int): List<Duration> {
    val start = TimeSource.Monotonic.markNow()
    while (start.elapsedNow() < WARM_UP) sink += work()
    return List(SAMPLES) {
        var runs = 0
        val sample = TimeSource.Monotonic.markNow()
        while (sample.elapsedNow() < SAMPLE) {
            sink += work()
            runs++
        }
        sample.elapsedNow() / runs
    }
}

/** Only the work of the Compose runtime: the functions of 100 rows, for the first time and again. */
private fun composition(show: (String, List<Duration>) -> Unit) = runBlocking {
    val clock = BroadcastFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    launch(clock, start = CoroutineStart.UNDISPATCHED) { recomposer.runRecomposeAndApplyChanges() }
    fun compose(rows: Rows) =
        Composition(Nothing, recomposer).apply {
            setContent {
                RowsContent(rows) { text ->
                    ComposeNode<Unit, Nothing>({}) { set(text) { sink += it.length } }
                }
            }
        }
    show("rows-first", measure { compose(Rows()).dispose().let { 1 } })
    val rows = Rows()
    val composition = compose(rows)
    var frame = 0L
    show(
        "rows-again",
        measure {
            rows.selected++
            Snapshot.sendApplyNotifications()
            yield()
            clock.sendFrame(++frame)
            yield()
            1
        },
    )
    composition.dispose()
    coroutineContext.cancelChildren()
}

/** A whole screen with layout and drawing, into a picture and without a graphics card. */
private fun screen(show: (String, List<Duration>) -> Unit) {
    var time = 0L
    fun scene(content: @androidx.compose.runtime.Composable () -> Unit) =
        ImageComposeScene(1170, 2532, Density(3f)) { MaterialTheme(content = content) }
    show(
        "screen-first",
        measure {
            scene { App() }.run {
                render(0)
                close()
            }
            1
        },
    )
    val state = Shop1State(shop1Products())
    val scene = scene { Shop1(state) }
    scene.render(0)
    show(
        "screen-again",
        measure {
            state.add(0)
            Snapshot.sendApplyNotifications()
            time += 16_000_000
            scene.render(time)
            1
        },
    )
    scene.close()
}

private object Nothing : AbstractApplier<Unit>(Unit) {
    override fun insertTopDown(index: Int, instance: Unit) {}

    override fun insertBottomUp(index: Int, instance: Unit) {}

    override fun remove(index: Int, count: Int) {}

    override fun move(from: Int, to: Int, count: Int) {}

    override fun onClear() {}
}

private val WARM_UP = 1000.milliseconds
private val SAMPLE = 30.milliseconds
private const val SAMPLES = 31
