@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.TEMPLATES
import at.quickme.overdub.compiler.codegen.constant
import at.quickme.overdub.compiler.codegen.root
import at.quickme.overdub.compiler.codegen.sha
import java.io.File
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

private const val RESOURCES = "org.jetbrains.compose.resources"

/** Text resources in a patch. */
object Texts {
    /**
     * Connects `loadText` in the template `Resources.kt` with the function of Compose that loads a
     * text and keeps it. That one is not public: if a version of Compose does not have it, patches
     * cannot contain texts.
     */
    fun connect(m: IrModuleFragment, ctx: IrPluginContext): Boolean {
        val load =
            m.files
                .flatMap { it.declarations }
                .filterIsInstance<IrSimpleFunction>()
                .firstOrNull {
                    it.name.asString() == "loadText" &&
                        (it.parent as IrFile).packageFqName.asString().startsWith(TEMPLATES)
                } ?: return false
        val id = CallableId(FqName(RESOURCES), Name.identifier("getStringItem"))
        val compose =
            ctx.referenceFunctions(id).singleOrNull {
                it.owner.isSuspend &&
                    it.owner.parameters.map { p -> p.type.classFqName } ==
                        load.parameters.map { p -> p.type.classFqName }
            } ?: return false
        load.body =
            DeclarationIrBuilder(ctx, load.symbol).irBlockBody {
                +irCall(compose).also { c ->
                    load.parameters.forEachIndexed { i, p -> c.arguments[i] = irGet(p) }
                }
            }
        return true
    }
}

class PatchText(val path: String, val offset: Long, val size: Long, val record: ByteArray)

/** Takes changed texts out of the files that Compose generates into [root]. */
class TextFiles(private val root: File, private val ctx: IrPluginContext) {
    val texts = LinkedHashMap<Pair<String, Long>, PatchText>()

    /**
     * Lets the accessor made of [items] read its text from the patch. False if that is not
     * possible, then nothing has changed.
     *
     * @param hash what Compose has computed from the text in all languages
     */
    fun carry(items: List<IrConstructorCall>, hash: Int?): Boolean {
        val found = items.map { find(it) ?: return false }
        if (found.isEmpty()) return false
        // the files could be left over from another build
        if (
            hash !=
                found.fold(0) { h, t -> h * 31 + t.record.decodeToString().content().hashCode() }
        )
            return false
        for ((item, text) in items.zip(found)) {
            texts[text.path to text.offset] = text
            item.arguments[item.index("path")] =
                IrConstImpl.string(-1, -1, ctx.irBuiltIns.stringType, text.path)
        }
        return true
    }

    private fun find(item: IrConstructorCall): PatchText? {
        val path = constant(item.arguments[item.index("path")]) as? String ?: return null
        val offset = (constant(item.arguments[item.index("offset")]) as? Number)?.toLong()
        val size = (constant(item.arguments[item.index("size")]) as? Number)?.toLong()
        if (offset == null || size == null || offset < 0 || size <= 0) return null
        // composeResources/<package>/values/strings.commonMain.cvr
        val name = path.substringAfter("composeResources/").substringAfter('/')
        val file =
            root
                .listFiles()
                .orEmpty()
                .map { File(it, "composeResources/$name") }
                .singleOrNull {
                    it.isFile
                } ?: return null
        val bytes = file.readBytes()
        if (offset + size > bytes.size) return null
        val record = bytes.copyOfRange(offset.toInt(), (offset + size).toInt())
        return PatchText("overdub/" + sha(record.decodeToString()), offset, size, record)
    }

    /** A record is `type|key|content`. */
    private fun String.content() = substringAfter('|').substringAfter('|')

    private fun IrConstructorCall.index(name: String) =
        symbol.owner.parameters.indexOfFirst { it.name.asString() == name }

    private fun constant(e: IrExpression?): Any? =
        when (e) {
            is IrConst -> e.value
            is IrStringConcatenation ->
                e.arguments.map { constant(it) ?: return null }.joinToString("")
            is IrGetField -> constant(e.symbol.owner.initializer?.expression)
            is IrCall ->
                e.symbol.owner.correspondingPropertySymbol
                    ?.owner
                    ?.takeIf { it.isConst }
                    ?.let { constant(it.backingField?.initializer?.expression) }
            else -> null
        }
}
