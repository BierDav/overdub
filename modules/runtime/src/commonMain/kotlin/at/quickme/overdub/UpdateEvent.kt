package at.quickme.overdub

/**
 * Something that happened to the updates of this app: the result of [Updates.check], and what
 * `onEvent` of `OverdubApp.start` gets for logs. The last event of a check is its result.
 *
 * @property message for people. It can change with every version, so compare the [kind].
 * @property update the number of the update that this is about, if there is one
 */
public class UpdateEvent
internal constructor(
    public val kind: Kind,
    public val message: String,
    public val update: Long? = null,
) {
    /** Later versions can have more of them, so a `when` needs an `else`. */
    public enum class Kind {
        /**
         * The next start runs something else than this one: the [update], or the app as it was
         * shipped if that is a withdrawal or null.
         */
        READY,
        /** The server has nothing newer. */
        UP_TO_DATE,
        /** No connection, or no useful answer. The next check may work. */
        OFFLINE,
        /** An update is damaged, for another build or not signed with a key of the app. */
        REFUSED,
        /** The app has given up an update that did not work. */
        WENT_BACK,
        /** The files of the updates could not be read or written. */
        STORAGE,
        /** The app uses Overdub in a way that is probably a mistake. */
        WARNING,
    }

    override fun toString(): String = "[overdub] $message"
}

internal val READY = UpdateEvent.Kind.READY
internal val WARNING = UpdateEvent.Kind.WARNING
