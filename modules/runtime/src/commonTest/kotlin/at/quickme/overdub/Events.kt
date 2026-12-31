package at.quickme.overdub

/** What a store has told since the last start. */
internal class Events : (UpdateEvent) -> Unit {
    val all = ArrayList<UpdateEvent>()

    override fun invoke(event: UpdateEvent) {
        all += event
    }

    val kinds
        get() = all.map { it.kind }

    /** The last thing that somebody has to know, null if all is well. */
    val problem: String?
        get() =
            all.lastOrNull()
                ?.takeIf { it.kind != READY && it.kind != UpdateEvent.Kind.UP_TO_DATE }
                ?.message
}

internal fun UpdateStore.takes(update: ByteArray) = accept(update).kind == READY

internal fun UpdateStore.finds(server: String, groups: Set<String> = emptySet()) =
    check(server, groups).kind == READY
