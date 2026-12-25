package sample

import at.quickme.overdub.Updates
import at.quickme.overdub.dotkt.Host
import System.AppContext

fun main(args: Array<String>) {
    if (args.size >= 2) {
        AppContext.SetSwitch("Overdub.DisableJit", args.getOrNull(2) == "interpret")
        Updates.start(args[0], args[1], Host)
        check(Updates.problem == null) { Updates.problem.orEmpty() }
        if (args.size == 4) check(Updates.download(args[3])) { Updates.problem.orEmpty() }
    }
    println(result())
    Updates.worked()
}
