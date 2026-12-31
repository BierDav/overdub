package at.quickme.overdub
// Alone in this file on purpose: Kotlin/Native registers mutable references with the GC in the lazy
// file init, so a file with `overdubTab` in it would cost
// every instrumented function a second check. A file with only a constant Boolean has no init.
/**
 * Read first in every instrumented function: one load and one branch as long as there is no patch.
 */
@OverdubCompilerApi
var overdubOn: Boolean = false
    internal set
