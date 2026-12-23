package at.quickme.overdub
/**
 * null = no patch installed. Otherwise index = function id of the host build, value = patched
 * function.
 */
@PublishedApi internal var overdubTab: Array<Fn?>? = null

fun overdubCheck(id: Int): Boolean {
    val t = overdubTab
    return t != null && t[id] != null
}
