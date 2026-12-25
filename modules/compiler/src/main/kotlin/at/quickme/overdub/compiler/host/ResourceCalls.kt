@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.isTemplate
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.builders.irBlockBody
import org.jetbrains.kotlin.ir.builders.irCall
import org.jetbrains.kotlin.ir.builders.irEqualsNull
import org.jetbrains.kotlin.ir.builders.irGet
import org.jetbrains.kotlin.ir.builders.irIfThenElse
import org.jetbrains.kotlin.ir.builders.irImplicitCast
import org.jetbrains.kotlin.ir.builders.irNull
import org.jetbrains.kotlin.ir.builders.irReturn
import org.jetbrains.kotlin.ir.builders.irTemporary
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrSimpleFunction
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.symbols.IrSimpleFunctionSymbol
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.makeNotNull
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid
import org.jetbrains.kotlin.name.CallableId
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name

/**
 * Leads the calls of the app to the functions of Compose that read images, fonts and files through
 * those in the template `ResourceFiles.kt`, which look into the update first.
 */
internal class ResourceCalls(private val m: IrModuleFragment, private val ctx: IrPluginContext) {
    private val templates =
        m.files
            .filter { it.isTemplate() }
            .flatMap { it.declarations }
            .filterIsInstance<IrSimpleFunction>()

    private val wrappers = templates.filter { it.name.asString() in READERS }.associateBy(::key)

    /** Whether this Compose reads fonts only from the disk, as the one for Android does. */
    var needsFontFiles = false
        private set

    /**
     * Connects the template with what is not public in Compose. False if this version of Compose
     * does not have it, then updates cannot contain files.
     */
    fun connect(): Boolean {
        if (wrappers.size != READERS.size) return false
        val item = templates.singleOrNull { it.name.asString() == "itemOf" } ?: return false
        val path = templates.singleOrNull { it.name.asString() == "pathOf" } ?: return false
        val find =
            ctx.referenceFunctions(id("getResourceItemByEnvironment")).singleOrNull {
                it.owner.parameters.map { p -> p.type.classFqName } ==
                    item.parameters.map { p -> p.type.classFqName }
            } ?: return false
        val itemPath =
            ctx.referenceProperties(
                    CallableId(
                        FqName(COMPOSE_RESOURCES),
                        FqName("ResourceItem"),
                        Name.identifier("path"),
                    )
                )
                .singleOrNull()
                ?.owner
                ?.getter ?: return false
        pass(item, find)
        pass(path, itemPath.symbol)
        return connectFonts()
    }

    /** Lets a function of the template call [to] with all that it gets. */
    private fun pass(from: IrSimpleFunction, to: IrSimpleFunctionSymbol) {
        from.body =
            DeclarationIrBuilder(ctx, from.symbol).irBlockBody {
                val call = irCall(to)
                from.parameters.forEachIndexed { i, p -> call.arguments[i] = irGet(p) }
                +irReturn(call)
            }
    }

    /** Only Compose for Android has a font that is made from a file and nothing else. */
    private fun connectFonts(): Boolean {
        val template = templates.singleOrNull { it.name.asString() == "fontOnDisk" } ?: return false
        val fonts =
            ctx.referenceFunctions(
                CallableId(FqName("androidx.compose.ui.text.font"), Name.identifier("Font"))
            )
        fun hasAssets(f: IrFunction) =
            f.parameters.any {
                it.type.classFqName?.asString() == "android.content.res.AssetManager"
            }
        if (fonts.none { hasAssets(it.owner) }) return true
        needsFontFiles = true
        val rest = template.parameters.drop(1).map { it.type.classFqName }
        val font =
            fonts.singleOrNull {
                val types = it.owner.parameters.map { p -> p.type.classFqName }
                types.firstOrNull()?.asString() == "java.io.File" && types.drop(1) == rest
            } ?: return false
        val onDisk =
            ctx.referenceFunctions(
                    CallableId(FqName("at.quickme.overdub"), Name.identifier("onDisk"))
                )
                .single()
        template.body =
            DeclarationIrBuilder(ctx, template.symbol).irBlockBody {
                val file =
                    irTemporary(
                        irCall(onDisk).also { it.arguments[0] = irGet(template.parameters[0]) }
                    )
                val made = irCall(font)
                template.parameters.forEachIndexed { i, p -> made.arguments[i] = irGet(p) }
                made.arguments[0] = irImplicitCast(irGet(file), file.type.makeNotNull())
                +irReturn(
                    irIfThenElse(
                        template.returnType,
                        irEqualsNull(irGet(file)),
                        irNull(),
                        made,
                    )
                )
            }
        return true
    }

    /** At the end of the store build, when the entry points for updates are there as well. */
    fun redirect() {
        val lead =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitCall(expression: IrCall) {
                    val f = expression.symbol.owner
                    if (f.isReader()) wrappers[key(f)]?.let { expression.symbol = it.symbol }
                    super.visitCall(expression)
                }

                override fun visitFunctionReference(expression: IrFunctionReference) {
                    val f = expression.symbol.owner
                    if (f.isReader()) wrappers[key(f)]?.let { expression.symbol = it.symbol }
                    super.visitFunctionReference(expression)
                }
            }
        for (f in m.files) if (!f.isTemplate() && f.packageFqName.asString() != COMPOSE_RESOURCES)
            f.acceptVoid(lead)
    }

    internal companion object {
        const val COMPOSE_RESOURCES = "org.jetbrains.compose.resources"

        /** Everything in Compose that reads a file. `getResourceUri` only says where one is. */
        private val READERS =
            setOf(
                "painterResource",
                "imageResource",
                "vectorResource",
                "Font",
                "getDrawableResourceBytes",
                "getFontResourceBytes",
                "readResourceBytes",
            )

        /** The same for the name of an entry point. */
        fun isReader(key: String) =
            key.startsWith("call:$COMPOSE_RESOURCES/") &&
                key.substringBefore('(').substringAfterLast('/') in READERS

        /** Whether the store build leads calls of this function into the update. */
        fun IrFunction.isReader() =
            name.asString() in READERS &&
                (parent as? IrPackageFragment)?.packageFqName?.asString() == COMPOSE_RESOURCES

        private fun key(f: IrFunction) =
            f.name.asString() + f.parameters.map { it.type.classFqName?.asString() }

        private fun id(name: String) = CallableId(FqName(COMPOSE_RESOURCES), Name.identifier(name))
    }
}
