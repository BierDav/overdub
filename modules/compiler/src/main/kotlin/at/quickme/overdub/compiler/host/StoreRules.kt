@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.Item
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrFunctionAccessExpression
import org.jetbrains.kotlin.ir.expressions.IrFunctionExpression
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * App Store Connect refuses an app that mentions one of these functions of Apple without a text in
 * `Info.plist` that says why (ITMS-90683), also if nothing ever calls it. So the store build does
 * not offer them to updates by itself.
 *
 * @param framework such as `platform.AVFAudio`
 * @param name of a function or property, such as `requestRecordPermission`
 */
internal fun asksForPermission(framework: String, name: String): Boolean =
    framework !in WITHOUT_REASON && PERMISSION.containsMatchIn(name)

/** They have such names, too, but need no text: push messages, shared records, web pages, … */
private val WITHOUT_REASON =
    setOf(
        "platform.AuthenticationServices",
        "platform.BrowserEngineKit",
        "platform.CloudKit",
        "platform.GameKit",
        "platform.PDFKit",
        "platform.PassKit",
        "platform.UIKit",
        "platform.UserNotifications",
        "platform.WebKit",
    )

private val PERMISSION =
    Regex(
        // the privacy settings of the system, and whether the user has agreed
        "[pP]ermission|[aA]uthorization|^request\\w*Access|" +
            // Face ID, photos, music, motion and Siri ask at the first use
            "^evaluate(Policy|AccessControl)|^performChanges|^deviceOwner|" +
            "^start\\w*(Location|Heading|ActivityUpdates|Pedometer|Motion|Altitude)|" +
            "^start(Monitoring|Ranging)\\w|^requestLocation$|^query(Activity|Pedometer)"
    )

/**
 * A constructor contains the start values of all fields. The JVM takes no method over 64 KiB, and
 * the checks alone can fill it. Then they are left out: an update that changes one of these start
 * values is refused.
 */
internal fun itemsOfLargeConstructors(items: List<Item>): Set<Item> =
    items
        .filter { it.kind == "init" || it.kind == "anon" }
        .groupBy { it.owner.parent to ((it.owner as? IrField)?.isStatic == true) }
        .values
        .filter { group ->
            val arguments = group.maxOf { it.params.size } * ARGUMENT
            group.sumOf { CHECK + size(it.e!!) } + StartArguments.arrays(group) * arguments > MOST
        }
        .flatten()
        .toSet()

/** About as many bytes as [e] has as code. */
private fun size(e: IrElement): Int {
    val counter = CodeSize()
    e.acceptVoid(counter)
    return counter.bytes
}

private class CodeSize : IrVisitorVoid() {
    var bytes = 0
    private val inside = HashSet<IrFunction>()

    override fun visitElement(element: IrElement) {
        bytes += ELEMENT
        element.acceptChildrenVoid(this)
    }

    // the code of a lambda is somewhere else
    override fun visitFunction(declaration: IrFunction) = Unit

    override fun visitClass(declaration: IrClass) = Unit

    override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
        super.visitFunctionAccess(expression)
        val f = expression.symbol.owner
        if (!f.isInline || !inside.add(f)) return
        // The compiler copies the function to here, with its lambdas.
        f.body?.acceptVoid(this) ?: run { bytes += INLINE }
        for (a in expression.arguments) (a as? IrFunctionExpression)
            ?.function
            ?.body
            ?.acceptVoid(this)
        inside.remove(f)
    }
}

private const val CHECK = 45
/** It goes into an array, as an object. */
internal const val ARGUMENT = 11
private const val ELEMENT = 5
/** An inline function of a library, whose code is not known here. */
private const val INLINE = 100
private const val MOST = 48 * 1024

/**
 * Another compiler plugin has declared a function in [m], but not written its code yet. Overdub
 * would take the empty function for the real one, and an update for it would do nothing.
 */
internal fun unfinished(m: IrModuleFragment): String? {
    var found: IrSimpleFunction? = null
    m.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) {
                if (found == null) element.acceptChildrenVoid(this)
            }

            override fun visitSimpleFunction(declaration: IrSimpleFunction) {
                val isEmpty =
                    declaration.origin is IrDeclarationOrigin.GeneratedByPlugin &&
                        declaration.body == null &&
                        declaration.modality != Modality.ABSTRACT &&
                        !declaration.isFakeOverride &&
                        !declaration.isExternal &&
                        !declaration.isExpect
                if (isEmpty) found = declaration else super.visitSimpleFunction(declaration)
            }
        }
    )
    val f = found ?: return null
    val plugin = (f.origin as IrDeclarationOrigin.GeneratedByPlugin).pluginKey!!
    return "${f.kotlinFqName} has no code yet. The compiler plugin that writes it " +
        "(${plugin::class.java.name}) runs after Overdub. Apply its Gradle plugin before " +
        "at.quickme.overdub, or add the compiler argument -Xcompiler-plugin-order=<its ID>>at.quickme.overdub"
}
