package at.quickme.overdub.ui;

import dev.nucleusframework.window.tao.DecoratedDialogKt;
import dev.nucleusframework.window.tao.TaoWindow;

/**
 * Nucleus gives its dialogs and satellites an owner, but has no public way to do it for a window
 * without a frame. The function is internal in Kotlin. Java can call it, and the compiler still
 * checks that it is there.
 */
final class NucleusOwner {
    private NucleusOwner() {}

    /** The window stays above its owner, but not above other apps. */
    static boolean set(TaoWindow window, TaoWindow owner) {
        try {
            DecoratedDialogKt.applyWindowOwnerRelationship(window, owner, false, false);
            return true;
        } catch (LinkageError changed) {
            return false; // another version of Nucleus
        }
    }
}
