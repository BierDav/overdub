package at.quickme.overdub

import at.quickme.overdub.op.Op
import kotlin.concurrent.Volatile

/**
 * null = no patch installed. Otherwise index = function id of the host build, value = patched
 * function.
 *
 * Other threads may already run app code while an update is installed, and must not see half of it.
 * This costs nothing without an update: functions of the app only come here if [overdubOn] is set.
 */
@Volatile @PublishedApi internal var overdubTab: Array<Fn?>? = null

/** The same for every module of the app, by [OverdubHost.number]. The first one is [overdubTab]. */
@Volatile internal var overdubTabs: Array<Array<Fn?>>? = null

/**
 * The last function that each entry had in an update that is gone. Null in an ordinary app. It
 * keeps those updates in memory: nobody can tell when the last call has begun.
 */
@Volatile private var overdubGone: Array<Array<Fn?>>? = null

/**
 * The function behind an entry that has just been checked. If the update went away since then, the
 * call still belongs to it, as if it had begun a moment earlier.
 */
internal fun entered(module: Int, id: Int): Fn =
    overdubTabs?.get(module)?.get(id) ?: overdubGone!![module][id]!!

/** Installs the functions in [new], or none. */
internal fun replaceEntries(new: Array<Array<Fn?>>?) {
    val old = overdubTabs
    if (old != null) {
        val gone = overdubGone
        overdubGone =
            Array(old.size) { m ->
                val before = gone?.getOrNull(m)
                Array(old[m].size) { id -> old[m][id] ?: before?.getOrNull(id) }
            }
    }
    overdubTabs = new
    overdubTab = new?.get(0)
    overdubOn = new != null
}

/** Hot reload: which functions of the app ran since it was set. Null outside of development. */
internal var overdubSeen: BooleanArray? = null

/** The same for every module of the app, by [OverdubHost.number]. */
internal var overdubSeenIn: List<BooleanArray>? = null

/** Hot reload: notes which functions of an app run. On the UI thread, like every live install. */
@OverdubInternalApi
class Seen(host: OverdubHost) {
    private val functions = host.parts.map { BooleanArray(it.nFns) }

    fun start() {
        overdubSeenIn = functions
        overdubSeen = functions[0]
        // without an update, the app's functions skip the check that notes them
        overdubOn = true
    }

    fun stop() {
        overdubSeen = null
        overdubSeenIn = null
        overdubOn = overdubTab != null
    }

    /** @param entry the number of a function in an update */
    operator fun contains(entry: Int) = functions[entry ushr Op.PART][entry and Op.IN_PART]
}

/**
 * Hot reload: the arguments of calls of composable functions that are others than in the last
 * version, while their callers run again: the name of the call plus the first bit of the argument
 * in its `$changed` flags. Null at any other time.
 */
@OverdubInternalApi var overdubFresh: Set<Int>? = null

/**
 * The `$changed` flags of a call, with the name of the call in the upper half. Compose has three
 * bits for every argument, and 011 means that it never changes. If it did, it has to be 010.
 */
internal fun overdubFlags(call: Long): Int {
    val flags = call.toInt()
    val fresh = overdubFresh
    if (fresh.isNullOrEmpty()) return flags
    val name = (call ushr 32).toInt()
    var r = flags
    for (bit in 1..28 step 3) if (flags ushr bit and 7 == 3 && name + bit in fresh)
        r = r and (1 shl bit).inv()
    return r
}

/** Public so that the compiler can emit calls from another module. */
@RequiresOptIn("This entry point is for code emitted by the Overdub compiler plugin.")
@Retention(AnnotationRetention.BINARY)
annotation class OverdubCompilerApi

/** For the tools, tests and other modules of Overdub. It can change in every version. */
@RequiresOptIn("This is for Overdub itself. Apps use OverdubApp and Updates.")
@Retention(AnnotationRetention.BINARY)
annotation class OverdubInternalApi

/** Whether an update has one of these functions, or may have to see that one of them runs. */
@OverdubCompilerApi
fun overdubCheckAny(first: Int, last: Int): Boolean {
    val t = overdubTab
    return overdubSeen != null || t != null && hasAny(t, first, last)
}

/** Each new object of a class can ask this, so it creates nothing. */
internal fun hasAny(t: Array<out Any?>, first: Int, last: Int): Boolean {
    for (i in first..last) if (t[i] != null) return true
    return false
}

@OverdubCompilerApi
fun overdubCheck(id: Int): Boolean {
    overdubSeen?.set(id, true)
    val t = overdubTab
    return t != null && t[id] != null
}
