package sample

import at.quickme.overdub.OverdubInternalApi
import at.quickme.overdub.UpdateEvent
import at.quickme.overdub.Updates
import at.quickme.overdub.dotkt.Host
import System.AppContext

@OptIn(OverdubInternalApi::class)
fun main(args: Array<String>) {
    if (args.size >= 2) {
        AppContext.SetSwitch("Overdub.DisableJit", args.getOrNull(2) == "interpret")
        var problem: String? = null
        Host.start(args[0], listOf(args[1]), args.getOrNull(3), checkNow = false) {
            if (it.kind != UpdateEvent.Kind.READY && it.kind != UpdateEvent.Kind.UP_TO_DATE) problem = it.message
        }
        check(problem == null) { problem.orEmpty() }
        if (args.size == 4) check(Updates.checkBlocking().kind == UpdateEvent.Kind.READY) { problem.orEmpty() }
    }
    println(result())
    Updates.confirm()
}
