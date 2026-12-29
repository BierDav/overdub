package at.quickme.overdub

import at.quickme.overdub.op.Op

/**
 * null = no patch installed. Otherwise index = function id of the host build, value = patched
 * function.
 */
@PublishedApi internal var overdubTab: Array<Fn?>? = null

/** The same for every module of the app, by [OverdubHost.number]. The first one is [overdubTab]. */
internal var overdubTabs: Array<Array<Fn?>>? = null

/** Hot reload: which functions of the app ran since it was set. Null outside of development. */
internal var overdubSeen: BooleanArray? = null

/** The same for every module of the app, by [OverdubHost.number]. */
internal var overdubSeenIn: List<BooleanArray>? = null

/** Hot reload: notes which functions of an app run. On the UI thread, like every live install. */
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
var overdubFresh: Set<Int>? = null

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

@OverdubCompilerApi
fun overdubCheck(id: Int): Boolean {
    overdubSeen?.set(id, true)
    val t = overdubTab
    return t != null && t[id] != null
}
