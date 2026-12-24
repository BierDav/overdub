package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.codegen.root

/**
 * Library API that every store build offers to updates although the app does not use it yet. What
 * the app does use comes on top, see [LibraryUse].
 *
 * An entry is a package or, as `package/Name`, one class or function. A package that is not on the
 * classpath costs nothing. A longer list makes the app bigger, a shorter one refuses more updates.
 */
internal object LibraryApi {
    val DEFAULT: List<String> =
        packages(
            "androidx.compose",
            """
            animation animation.core
            foundation foundation.contextmenu foundation.gestures foundation.gestures.snapping
            foundation.interaction foundation.layout foundation.lazy foundation.lazy.grid
            foundation.lazy.layout foundation.lazy.staggeredgrid foundation.relocation
            foundation.selection foundation.shape foundation.text foundation.text.input
            foundation.text.modifiers foundation.v2
            material3
            runtime runtime.saveable
            ui ui.draw ui.focus ui.geometry ui.graphics ui.graphics.blur ui.graphics.drawscope
            ui.graphics.layer ui.graphics.painter ui.graphics.shadow ui.hapticfeedback ui.input
            ui.input.pointer ui.input.pointer.util ui.layout ui.relocation ui.semantics ui.spatial
            ui.state ui.text ui.text.font ui.text.input ui.text.style ui.uikit ui.unit
            """,
        ) +
            packages(
                "kotlin",
                "collections comparisons io.encoding math random ranges sequences text time uuid",
            ) +
            packages("kotlinx.coroutines", "channels flow sync") +
            listOf("kotlin", "kotlinx.coroutines") +
            // Also the type aliases of Java's exceptions, which a package does not list
            names(
                "kotlin",
                """
                Any Boolean Char CharSequence Comparable Comparator Double Float Int Lazy Long Number
                Pair Result String Throwable Triple
                ArithmeticException ClassCastException ConcurrentModificationException Error
                Exception IllegalArgumentException IllegalStateException IndexOutOfBoundsException
                NoSuchElementException NullPointerException NumberFormatException RuntimeException
                UnsupportedOperationException
                """,
            ) +
            names("kotlin.enums", "EnumEntries") +
            names("kotlin.reflect", "KCallable KProperty KProperty0") +
            // What generated serializers call
            names(
                "kotlinx.serialization",
                "KSerializer MissingFieldException UnknownFieldException",
            ) +
            names("kotlinx.serialization.builtins", "ListSerializer nullable") +
            names("kotlinx.serialization.descriptors", "SerialDescriptor") +
            names(
                "kotlinx.serialization.encoding",
                "CompositeDecoder CompositeEncoder Decoder Encoder",
            ) +
            names(
                "kotlinx.serialization.internal",
                """
                ArrayListSerializer BooleanSerializer DoubleSerializer FloatSerializer
                GeneratedSerializer IntSerializer LongSerializer PluginGeneratedSerialDescriptor
                StringSerializer throwMissingFieldException
                """,
            ) +
            names("kotlinx.serialization.json", "Json") +
            // An app that links a class of a newer iOS version does not start on an older one, so
            // these are only old and common ones, each with its class object.
            names(
                "platform.UIKit",
                """
                UIActivityIndicatorView UIActivityIndicatorViewMeta UIAlertAction UIAlertActionMeta
                UIAlertController UIAlertControllerMeta UIDevice UIDeviceMeta UIScreen UIScreenMeta
                UIView UIViewController UIViewControllerMeta UIViewMeta
                """,
            )

    /** Interfaces that classes of an update may implement. Those of the app come on top. */
    val INTERFACES: List<String> =
        names("androidx.compose.animation.core", "Easing") +
            names(
                "androidx.compose.foundation.text.input",
                "InputTransformation OutputTransformation",
            ) +
            names("androidx.compose.runtime", "DisposableEffectResult") +
            names("androidx.compose.runtime.saveable", "Saver") +
            names("androidx.compose.ui.graphics", "Shape") +
            names("androidx.compose.ui.input.nestedscroll", "NestedScrollConnection") +
            names("androidx.compose.ui.layout", "MeasurePolicy") +
            names("androidx.compose.ui.text.input", "VisualTransformation") +
            names("kotlin", "Comparator") +
            names("kotlin.collections", "Iterable Iterator") +
            names("kotlin.properties", "ReadOnlyProperty ReadWriteProperty") +
            names("kotlin.sequences", "Sequence") +
            names("kotlinx.coroutines.flow", "FlowCollector") +
            names("kotlinx.serialization", "KSerializer") +
            names("kotlinx.serialization.internal", "GeneratedSerializer")

    /** Their classes are built into the compiler, so only single ones can be offered. */
    val WITHOUT_CLASSES = setOf("kotlin")

    private fun words(text: String) = text.split(Regex("\\s+")).filter { it.isNotEmpty() }

    private fun packages(root: String, names: String) = words(names).map { "$root.$it" }

    private fun names(pkg: String, names: String) = words(names).map { "$pkg/$it" }
}
