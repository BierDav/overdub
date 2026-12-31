package at.quickme.overdub.ui

import com.sun.jna.*
import com.sun.jna.Function as Native
import java.awt.image.BufferedImage

private val objc = NativeLibrary.getInstance("objc")
private val send = objc.getFunction("objc_msgSend")

/**
 * Opens windows behind those of others and leaves them the keyboard, on a Mac that somebody uses.
 * Tao brings its app to the front. Here AppKit only notes who would have the keyboard and tells
 * Tao, inside of this process. Events go directly to the windows, so no permission is needed.
 */
internal object QuietMac {
    private val graphics = NativeLibrary.getInstance("CoreGraphics")
    private val kept = mutableListOf<Callback>() // the garbage collector would take them

    /** The window that would have the keyboard. */
    var key: Pointer? = null
        private set

    private fun interface OneArgument : Callback {
        fun call(self: Pointer, selector: Pointer, argument: Pointer?)
    }

    fun install() {
        NativeLibrary.getInstance("AppKit")
        val policy =
            objc
                .getFunction("class_getMethodImplementation")
                .invokePointer(arrayOf(type("NSApplication"), selector("setActivationPolicy:")))
        replace("NSApplication", "setActivationPolicy:") { self, name, _ ->
            Native.getFunction(policy).invokeVoid(arrayOf(self, name, 1L)) // not in the Dock
        }
        replace("NSApplication", "activateIgnoringOtherApps:") { _, _, _ -> }
        replace("NSWindow", "makeKeyAndOrderFront:") { window, _, _ ->
            if (window.pointer("parentWindow") == null) window.tell("orderBack:", null)
            if (window.flag("canBecomeKeyWindow") && key != window) {
                key?.let { it.pointer("delegate")?.tell("windowDidResignKey:", null) }
                key = window
                window.pointer("delegate")?.tell("windowDidBecomeKey:", null)
            }
        }
    }

    fun windows(title: String): List<Pointer> {
        val all = app().pointer("windows")!!
        return (0 until all.long("count"))
            .map { all.pointer("objectAtIndex:", it)!! }
            .filter { it.pointer("title")!!.pointer("UTF8String")!!.getString(0) == title }
    }

    fun move(window: Pointer, x: Double, y: Double) = mouse(window, 5, x, y)

    fun click(window: Pointer, x: Double, y: Double) {
        mouse(window, 1, x, y)
        mouse(window, 2, x, y)
    }

    /** From the lower left corner of the window. */
    private fun mouse(window: Pointer, kind: Long, x: Double, y: Double) {
        val name =
            "mouseEventWithType:location:modifierFlags:timestamp:windowNumber:context:" +
                "eventNumber:clickCount:pressure:"
        val event =
            type("NSEvent")
                .pointer(
                    name,
                    kind,
                    x,
                    y,
                    0L,
                    0.0,
                    window.long("windowNumber"),
                    null,
                    0L,
                    1L,
                    1f as Any,
                )
        if (kind == 5L) window.pointer("contentView")!!.tell("mouseMoved:", event)
        else window.tell("sendEvent:", event)
    }

    fun escape(window: Pointer) {
        val text = type("NSString").pointer("stringWithUTF8String:", "\u001b")
        val name =
            "keyEventWithType:location:modifierFlags:timestamp:windowNumber:context:" +
                "characters:charactersIgnoringModifiers:isARepeat:keyCode:"
        for (kind in listOf(10L, 11L)) {
            val number = window.long("windowNumber")
            val event =
                type("NSEvent")
                    .pointer(name, kind, 0.0, 0.0, 0L, 0.0, number, null, text, text, NO, ESCAPE)
            window.tell("sendEvent:", event)
        }
    }

    // Apple packs what does not fit into registers, so the sizes matter.
    private const val NO: Byte = 0
    private const val ESCAPE: Short = 53

    /** What is on the screen of a window of this process. Null if this macOS cannot say. */
    fun picture(window: Pointer): BufferedImage? {
        val nowhere = Double.POSITIVE_INFINITY
        val image =
            graphics
                .getFunction("CGWindowListCreateImage")
                .invokePointer(
                    arrayOf<Any?>(
                        nowhere,
                        nowhere,
                        0.0,
                        0.0,
                        8,
                        window.long("windowNumber").toInt(),
                        1,
                    )
                ) ?: return null
        fun size(name: String) = graphics.getFunction(name).invokeLong(arrayOf(image)).toInt()
        val width = size("CGImageGetWidth")
        val height = size("CGImageGetHeight")
        val row = size("CGImageGetBytesPerRow")
        val provider = graphics.getFunction("CGImageGetDataProvider").invokePointer(arrayOf(image))
        val data = graphics.getFunction("CGDataProviderCopyData").invokePointer(arrayOf(provider))
        val foundation = NativeLibrary.getInstance("CoreFoundation")
        val bytes = foundation.getFunction("CFDataGetBytePtr").invokePointer(arrayOf(data))
        val picture = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB_PRE)
        for (y in 0 until height) {
            val line = bytes.getIntArray(y.toLong() * row, width)
            picture.raster.setDataElements(0, y, width, 1, line)
        }
        foundation.getFunction("CFRelease").invokeVoid(arrayOf(data))
        graphics.getFunction("CGImageRelease").invokeVoid(arrayOf(image))
        return picture
    }

    private fun app() = type("NSApplication").pointer("sharedApplication")!!

    private fun replace(type: String, method: String, body: (Pointer, Pointer, Pointer?) -> Unit) {
        val callback = OneArgument { self, name, argument ->
            // JNA would take the main thread away from Java afterwards, but Tao goes on with it.
            com.sun.jna.Native.detach(false)
            body(self, name, argument)
        }
        kept += callback
        objc
            .getFunction("class_replaceMethod")
            .invokePointer(arrayOf(type(type), selector(method), callback, "v@:@"))
    }
}

private fun type(name: String) = objc.getFunction("objc_getClass").invokePointer(arrayOf(name))

private fun selector(name: String) =
    objc.getFunction("sel_registerName").invokePointer(arrayOf(name))

internal fun Pointer.pointer(name: String, vararg arguments: Any?): Pointer? =
    send.invokePointer(arrayOf(this, selector(name), *arguments))

internal fun Pointer.long(name: String) = send.invokeLong(arrayOf(this, selector(name)))

internal fun Pointer.flag(name: String) =
    send.invokeInt(arrayOf(this, selector(name))) and 0xff != 0

internal fun Pointer.tell(name: String, argument: Any?) =
    send.invokeVoid(arrayOf(this, selector(name), argument))

private fun Native.invokeVoid(arguments: Array<Any?>) = invoke(Void::class.java, arguments)

private fun Native.invokePointer(arguments: Array<Any?>) =
    invoke(Pointer::class.java, arguments) as Pointer?

private fun Native.invokeLong(arguments: Array<Any?>) = invoke(Long::class.java, arguments) as Long
