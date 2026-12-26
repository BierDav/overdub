package at.quickme.overdub.cli

import at.quickme.overdub.BuildInventory
import at.quickme.overdub.PatchError
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
import kotlin.io.path.readLines

/** An app can join an existing static preview after the publisher has gone away. */
internal class Inventory : CliktCommand(name = "inventory") {
    override fun help(context: Context) =
        "Exports the link information from a trusted app manifest to a static preview site."

    private val manifests by
        argument("manifest").path(mustExist = true, canBeDir = false).multiple(required = true)
    private val to by option(help = "folder of the web server").path(canBeFile = false).required()

    override fun run() {
        for (file in manifests) {
            val inventory =
                try {
                    BuildInventory.fromManifest(file.readLines())
                } catch (e: PatchError) {
                    throw PrintMessage("$file: ${e.message}", 1, true)
                }
            Site(to).inventory(inventory)
            echo("${inventory.build}/inventory for ${inventory.family}")
        }
    }
}
