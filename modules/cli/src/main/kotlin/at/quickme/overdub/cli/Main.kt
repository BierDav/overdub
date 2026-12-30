package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.NoOpCliktCommand
import com.github.ajalt.clikt.core.main
import com.github.ajalt.clikt.core.subcommands

fun main(args: Array<String>) = overdub().main(args)

internal fun overdub(): CliktCommand =
    Main()
        .subcommands(
            Init(),
            Doctor(),
            Share(),
            Release(),
            Update(),
            Keygen(),
            Publish(),
            PublishApk(),
            track(),
            Inventory(),
            Withdraw(),
            Inspect(),
            Verify(),
            Dev(),
            Agent(),
        )

private class Main : NoOpCliktCommand(name = "overdub") {
    override fun help(context: Context) = "Over-the-air updates for Compose Multiplatform apps."
}
