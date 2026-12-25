package at.quickme.overdub

import Overdub.Clr.Jit

internal actual fun runCompiled(frame: Frame): Boolean {
    val fn = frame.fn
    if (frame.pc != 0 || fn.sync || fn.suspend || fn.handlers.isNotEmpty() || fn.ret == 0)
        return false
    val compiled = Jit.ForFunction(fn, fn.code, fn.nregs) ?: return false
    frame.rp = compiled.Run(frame.p)
    return true
}
