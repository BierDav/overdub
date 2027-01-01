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
    /**
     * Later versions can have more of them, so a `when` needs an `else`. That is why this is no
     * enum: with one, Kotlin would call the `else` redundant.
     */
    public class Kind private constructor(private val name: String) {
        override fun toString(): String = name

        public companion object {
            /**
             * The next start runs something else than this one: the [update], or the app as it was
             * shipped if that is a withdrawal or null.
             */
            public val READY: Kind = Kind("READY")
            /** The server has nothing newer. */
            public val UP_TO_DATE: Kind = Kind("UP_TO_DATE")
            /** No connection, or no useful answer. The next check may work. */
            public val OFFLINE: Kind = Kind("OFFLINE")
            /**
             * An update is damaged, for another build or not signed with a key of the app, or a
             * later key has ended the one that signed it.
             */
            public val REFUSED: Kind = Kind("REFUSED")
            /** The app has given up an update that did not work. */
            public val WENT_BACK: Kind = Kind("WENT_BACK")
            /** The files of the updates could not be read or written. */
            public val STORAGE: Kind = Kind("STORAGE")
            /** The app uses Overdub in a way that is probably a mistake. */
            public val WARNING: Kind = Kind("WARNING")
        }
    }

    override fun toString(): String = "[overdub] $message"
}

internal val READY = UpdateEvent.Kind.READY
internal val WARNING = UpdateEvent.Kind.WARNING
