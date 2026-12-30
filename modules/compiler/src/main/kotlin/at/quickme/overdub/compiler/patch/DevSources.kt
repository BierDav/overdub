@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.sha
import java.io.File
import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.util.*

/**
 * Before Compose moves lambdas and changes source offsets, record the text outside ordinary
 * function bodies. In particular a default expression, a property and an inline body all count.
 * Splitting at both ends of each body keeps two adjacent edits from hiding a declaration.
 */
internal class DevSources : IrGenerationExtension {
    val outlines = hashMapOf<String, String>()

    override fun generate(moduleFragment: IrModuleFragment, pluginContext: IrPluginContext) {
        for (source in moduleFragment.files) {
            val file = File(source.fileEntry.name)
            if (!file.isFile) continue
            val text = file.readText().replace("\r\n", "\n")
            val ranges = mutableListOf<IntRange>()
            fun scan(d: IrDeclaration) {
                if (d is IrClass) d.declarations.forEach(::scan)
                if (
                    d !is IrSimpleFunction ||
                        d.isInline ||
                        d.isFakeOverride ||
                        d.origin != IrDeclarationOrigin.DEFINED ||
                        d.correspondingPropertySymbol != null
                )
                    return
                val b = d.body ?: return
                if (b.startOffset >= 0 && b.endOffset in b.startOffset + 1..text.length)
                    ranges += b.startOffset until b.endOffset
            }
            source.declarations.forEach(::scan)
            var cursor = 0
            val outline = buildString {
                for (range in ranges.sortedBy { it.first }) {
                    if (range.first < cursor) continue
                    append(sha(text.substring(cursor, range.first))).append(' ')
                    cursor = range.last + 1
                }
                append(sha(text.substring(cursor)))
            }
            outlines[file.absolutePath] = sha(outline)
        }
    }
}
