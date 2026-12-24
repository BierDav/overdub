@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.ComposeFiles
import at.quickme.overdub.compiler.KnownText
import at.quickme.overdub.compiler.Res
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.host.ResourceCalls
import at.quickme.overdub.compiler.host.ResourceCalls.Companion.isReader
import at.quickme.overdub.compiler.isOfCompose
import at.quickme.overdub.compiler.known
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.IrClass
import org.jetbrains.kotlin.ir.declarations.IrFile
import org.jetbrains.kotlin.ir.declarations.IrFunction
import org.jetbrains.kotlin.ir.declarations.IrModuleFragment
import org.jetbrains.kotlin.ir.declarations.IrPackageFragment
import org.jetbrains.kotlin.ir.declarations.IrProperty
import org.jetbrains.kotlin.ir.expressions.IrCall
import org.jetbrains.kotlin.ir.expressions.IrExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionReference
import org.jetbrains.kotlin.ir.types.IrSimpleType
import org.jetbrains.kotlin.ir.types.IrType
import org.jetbrains.kotlin.ir.types.classFqName
import org.jetbrains.kotlin.ir.types.classOrNull
import org.jetbrains.kotlin.ir.types.typeOrNull
import org.jetbrains.kotlin.ir.util.kotlinFqName
import org.jetbrains.kotlin.ir.util.parentClassOrNull
import org.jetbrains.kotlin.ir.visitors.IrVisitorVoid
import org.jetbrains.kotlin.ir.visitors.acceptChildrenVoid
import org.jetbrains.kotlin.ir.visitors.acceptVoid

/**
 * Finds the code of the app that would go past an update and still use a file of the installed app.
 *
 * @param accessors the generated ones, such as `Res.drawable.icon`
 */
internal class ResourceUses(
    private val m: IrModuleFragment,
    private val prepared: ComposeFiles,
    private val accessors: Set<IrProperty>,
) {
    /** `Res.getUri` for a [path]. */
    private class Address(val path: KnownText, val place: String) {
        fun leadsTo(file: String): Boolean {
            if (path.canBe(file)) return true
            // a page has its pictures and styles next to it
            if (path.end.substringAfterLast('.', "").lowercase() in ALONE) return false
            return file.startsWith(path.start.substring(0, path.start.lastIndexOf('/') + 1))
        }
    }

    /** An image or a font in the hands of a function that reads it without asking the update. */
    private class Gift(
        val type: String,
        val accessor: IrProperty?,
        val to: String,
        val place: String,
    )

    private val addresses = ArrayList<Address>()
    private val gifts = ArrayList<Gift>()
    private var ownReader: String? = null

    /** Functions of the app that only pass a path on, like `Res.getUri`, and what they add. */
    private val passing = HashMap<IrFunction, KnownText>()

    init {
        for (f in m.files) if (!isGlue(f)) f.acceptVoid(Passing())
        for (f in m.files) if (!isGlue(f)) f.acceptVoid(Uses(f))
    }

    fun problems(changed: Map<String, PatchFile>, carried: List<Res>): List<String> {
        val result = LinkedHashSet<String>()
        fun refuse(all: Collection<PatchFile>, place: String, reason: String) {
            for ((isRemoved, files) in all.groupBy { it.isRemoved }) {
                val names =
                    files.take(NAMES).joinToString { it.label } +
                        if (files.size > NAMES) " and ${files.size - NAMES} more" else ""
                val what = if (isRemoved) "was removed" else "changed or is new"
                result += "file $names $what, but $place $reason. ${Resources.WAY_OUT}"
            }
        }
        ownReader?.let {
            refuse(changed.values, it, "uses a ResourceReader itself, which does not know updates")
        }
        for (a in addresses) {
            val files = changed.values.filter { a.leadsTo(it.path) }
            if (files.isNotEmpty())
                refuse(
                    files,
                    a.place,
                    "asks for an address with getUri, and whoever opens that, such as a player or " +
                        "a web view, only finds the file of the installed app. Read it with " +
                        "Res.readBytes",
                )
        }
        val byName = changed.values.associateBy { it.name }
        for (g in gifts) {
            val files =
                carried
                    .filter { it.p == g.accessor || g.accessor == null && it.isA(g.type) }
                    .flatMap { r -> r.paths().mapNotNull { byName[it] } }
                    .distinct()
            if (files.isNotEmpty())
                refuse(
                    files,
                    g.place,
                    "gives it to ${g.to}, which is not in this module and reads only the files " +
                        "of the installed app",
                )
        }
        return result.toList()
    }

    private fun Res.isA(type: String) =
        type == RESOURCE || p.getter?.returnType?.classFqName?.asString() == type

    /** The generated class `Res` is the app's own code, too, but the library of Compose is not. */
    private fun isGlue(f: IrFile) =
        f.packageFqName.asString().let {
            it == "at.quickme.overdub.templates" || it == ResourceCalls.COMPOSE_RESOURCES
        }

    private fun isLibrary(f: IrFunction) =
        f.outerFile().let { it == null || it.module !== m || isGlue(it) }

    private open class Everything : IrVisitorVoid() {
        override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)
    }

    /** `fun getUri(path: String) = getResourceUri("composeResources/app/" + path)` */
    private inner class Passing : Everything() {
        override fun visitFunction(declaration: IrFunction) {
            val path = declaration.parameters.lastOrNull()
            declaration.body?.acceptVoid(
                object : Everything() {
                    override fun visitCall(expression: IrCall) {
                        val text = expression.arguments.lastOrNull()?.known()
                        if (
                            expression.symbol.owner.isOfCompose("getResourceUri") &&
                                text?.start == prepared.root &&
                                path != null &&
                                declaration.name.asString() == "getUri"
                        )
                            passing[declaration] = KnownText(text.start, text.start, isWhole = true)
                        super.visitCall(expression)
                    }
                }
            )
            super.visitFunction(declaration)
        }
    }

    private inner class Uses(private val file: IrFile) : Everything() {
        private fun at(e: IrElement): String =
            file.fileEntry.name.substringAfterLast('/') +
                if (e.startOffset < 0) "" else ":${file.fileEntry.getLineNumber(e.startOffset) + 1}"

        override fun visitFunction(declaration: IrFunction) {
            if (declaration !in passing) super.visitFunction(declaration)
        }

        override fun visitClass(declaration: IrClass) {
            if (declaration.isReaderClass()) ownReader = at(declaration)
            super.visitClass(declaration)
        }

        override fun visitFunctionReference(expression: IrFunctionReference) {
            val f = expression.symbol.owner
            if (f in passing || f.isOfCompose("getResourceUri"))
                addresses += Address(KnownText.NOTHING, at(expression))
            super.visitFunctionReference(expression)
        }

        override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
            val f = expression.symbol.owner
            val before = passing[f]
            val path = expression.arguments.lastOrNull()
            when {
                before != null ->
                    addresses +=
                        Address(before + (path?.known() ?: KnownText.NOTHING), at(expression))
                f.isOfCompose("getResourceUri") ->
                    addresses += Address(path?.known() ?: KnownText.NOTHING, at(expression))
                f.isOfCompose("<get-LocalResourceReader>") ||
                    f.parentClassOrNull?.isReaderClass() == true -> ownReader = at(expression)
                isLibrary(f) && !f.isReader() -> gift(f, expression)
            }
            super.visitFunctionAccess(expression)
        }

        private fun gift(f: IrFunction, e: IrFunctionAccessExpression) {
            for ((p, a) in f.parameters.zip(e.arguments)) {
                val type = p.type.resource() ?: continue
                val name =
                    (f.parentClassOrNull?.kotlinFqName
                            ?: (f.parent as? IrPackageFragment)?.packageFqName)
                        ?.asString()
                gifts += Gift(type, a?.accessor(), "$name.${f.name.asString()}", at(e))
            }
        }
    }

    private fun IrExpression.accessor(): IrProperty? =
        (this as? IrCall)?.symbol?.owner?.correspondingPropertySymbol?.owner?.takeIf {
            it in accessors
        }

    /** The kind of image or font in this type, also as a type argument, null if there is none. */
    private fun IrType.resource(): String? =
        classFqName?.asString()?.takeIf { it in TYPES }
            ?: (this as? IrSimpleType)?.arguments?.firstNotNullOfOrNull {
                it.typeOrNull?.resource()
            }

    private fun IrClass.isReaderClass(): Boolean =
        kotlinFqName.asString() == "${ResourceCalls.COMPOSE_RESOURCES}.ResourceReader" ||
            superTypes.any { it.classOrNull?.owner?.isReaderClass() == true }

    private companion object {
        /** How many files a message names. */
        const val NAMES = 3
        const val RESOURCE = "${ResourceCalls.COMPOSE_RESOURCES}.Resource"
        val TYPES =
            setOf(
                RESOURCE,
                "${ResourceCalls.COMPOSE_RESOURCES}.DrawableResource",
                "${ResourceCalls.COMPOSE_RESOURCES}.FontResource",
            )

        /** Types of files that never point to other files. */
        val ALONE =
            ("aac avif bin bmp csv db flac gif heic ico jpeg jpg json m4a m4v mkv mov mp3 mp4 oga " +
                    "ogg ogv opus otf pdf png ttf txt wav webm webp woff woff2 zip")
                .split(' ')
                .toSet()
    }
}
