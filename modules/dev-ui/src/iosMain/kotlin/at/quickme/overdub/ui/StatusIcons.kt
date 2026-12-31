@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package at.quickme.overdub.ui

import androidx.compose.runtime.*
import androidx.compose.ui.uikit.LocalUIViewController
import kotlinx.cinterop.*
import platform.Foundation.NSSelectorFromString
import platform.UIKit.*
import platform.objc.*

@Composable
internal actual fun statusIcons(): StatusIcons? {
    val controller = LocalUIViewController.current
    return remember(controller) {
        StatusIcons { overDark ->
            val style = if (overDark) UIStatusBarStyleLightContent else UIStatusBarStyleDarkContent
            HeldStyle(controller.styling(), style)
        }
    }
}

/** UIKit asks a single controller for the color, seldom the one with the UI of Compose. */
private fun UIViewController.styling(): UIViewController {
    val top = generateSequence(this) { it.parentViewController }.last()
    return generateSequence(top) { it.childViewControllerForStatusBarStyle }.last()
}

/**
 * Answers for the [controller] of the app while this is open. The app can neither do that for us
 * nor notice it: what it answers itself stays as it is and counts again afterwards.
 */
private class HeldStyle(val controller: UIViewController, val style: UIStatusBarStyle) :
    AutoCloseable {
    init {
        StyleAnswers.replaceIn(object_getClass(controller))
        StyleAnswers.held += this
        controller.setNeedsStatusBarAppearanceUpdate()
    }

    override fun close() {
        StyleAnswers.held -= this
        controller.setNeedsStatusBarAppearanceUpdate()
    }
}

private typealias Answer = CFunction<(COpaquePointer?, COpaquePointer?) -> UIStatusBarStyle>

/**
 * A controller has no setter for its style, only a method that its class overrides. So this
 * replaces the method, once in each class. UIKit calls it only on the main thread.
 */
private object StyleAnswers {
    var held = emptyList<HeldStyle>()

    private val selector = NSSelectorFromString("preferredStatusBarStyle")
    private val replacement =
        staticCFunction<COpaquePointer?, COpaquePointer?, UIStatusBarStyle> { controller, name ->
            answer(controller, name)
        }
    private val originals = mutableMapOf<NativePtr, CPointer<Answer>>()
    /** The controller whose original is being asked, and the class that this one belongs to. */
    private var asking: Pair<NativePtr, ObjCClass>? = null

    fun replaceIn(type: ObjCClass?) {
        if (type == null || type.objcPtr() in originals) return
        val method = class_getInstanceMethod(type, selector) ?: return
        val original = method_getImplementation(method)?.reinterpret<Answer>() ?: return
        // A class above is replaced already, and this one inherits from it.
        if (original.rawValue == replacement.rawValue) return
        originals[type.objcPtr()] = original
        class_replaceMethod(
            type,
            selector,
            replacement.reinterpret(),
            method_getTypeEncoding(method)?.toKString(),
        )
    }

    fun answer(controller: COpaquePointer?, name: COpaquePointer?): UIStatusBarStyle {
        held
            .lastOrNull { it.controller.objcPtr() == controller.rawValue }
            ?.let {
                return it.style
            }
        // The original can call super, which can be replaced too. Go on above it then.
        val before = asking
        val start =
            if (before?.first == controller.rawValue) class_getSuperclass(before.second)
            else object_getClass(interpretObjCPointer(controller.rawValue))
        val type =
            generateSequence(start) { class_getSuperclass(it) }.first { it.objcPtr() in originals }
        asking = controller.rawValue to type
        try {
            return originals.getValue(type.objcPtr()).invoke(controller, name)
        } finally {
            asking = before
        }
    }
}
