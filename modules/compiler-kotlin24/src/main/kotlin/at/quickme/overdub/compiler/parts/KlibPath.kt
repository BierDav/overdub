package at.quickme.overdub.compiler.parts

import java.nio.file.Path
import org.jetbrains.kotlin.library.Klib

/** Kotlin 2.5 provides this property directly. Kotlin 2.4 only has the original path. */
internal val Klib.canonicalPath: Path
    get() = path.toRealPath()
