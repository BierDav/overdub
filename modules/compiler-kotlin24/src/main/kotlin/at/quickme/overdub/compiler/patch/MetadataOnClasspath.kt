package at.quickme.overdub.compiler.patch

import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments

/**
 * Kotlin 2.5 has this option for its incremental runner. Kotlin 2.4 never tracks metadata there.
 */
@Suppress("UnusedReceiverParameter")
internal var K2JVMCompilerArguments.useMetadataOnIncrementalClasspath: Boolean
    get() = false
    set(_) = Unit
