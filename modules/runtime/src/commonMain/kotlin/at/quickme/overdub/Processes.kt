package at.quickme.overdub

/**
 * Locks in a file, which other processes of the app see. The system takes them back when the
 * process ends, however that happens. Without a folder or on a disk that has no locks, this process
 * counts as the only one.
 */
internal expect class FileLocks(folder: String) {
    /** Tries for [millis]. False if another process has it. */
    fun take(lock: Int, shared: Boolean, millis: Int): Boolean

    /** Makes the folder, which is not there as long as an app has no updates. */
    fun prepare()

    fun giveBack(lock: Int)
}

/** The processes of the app that use the updates in one folder. There is one of these for each. */
internal class Processes private constructor(folder: String) {
    private val threads = newLock()
    private val files = FileLocks(folder)
    private var depth = 0

    /**
     * Inside of [oneAtATime]: no other process can be in the middle of a change. False if one had
     * the lock for too long.
     */
    var isSure = true
        private set

    /**
     * While [action] reads and changes the files, no other process does. If one keeps the lock for
     * too long, for example because the system has frozen it, the app goes on without: a start must
     * not hang. Then [isSure] is false, and nothing may be changed.
     *
     * @param writes false if there is nothing to do as long as the app has no updates
     */
    fun <T> oneAtATime(writes: Boolean = true, action: () -> T): T = locked {
        if (writes) files.prepare()
        try {
            if (depth++ == 0) isSure = files.take(CHANGE, shared = false, PATIENCE)
            action()
        } finally {
            if (--depth == 0) files.giveBack(CHANGE)
        }
    }

    /**
     * From now on until its end, this process may use the files of an update.
     *
     * @return whether it is the only one
     */
    fun enter(): Boolean = locked {
        files.giveBack(ALIVE)
        val isAlone = files.take(ALIVE, shared = false, 0)
        if (isAlone) files.giveBack(ALIVE)
        files.take(ALIVE, shared = true, 0)
        isAlone
    }

    /** Until [decided], nobody knows whether this start works. False if another one is that far. */
    fun tries(): Boolean = locked { files.take(TRIAL, shared = false, 0) }

    fun decided() = locked { files.giveBack(TRIAL) }

    private fun <T> locked(action: () -> T): T {
        lockOn(threads)
        try {
            return action()
        } finally {
            lockOff(threads)
        }
    }

    companion object {
        const val FILE = "lock"

        private const val CHANGE = 0
        private const val TRIAL = 1
        private const val ALIVE = 2
        private const val PATIENCE = 1_000

        private val all = HashMap<String, Processes>()
        private val lock = newLock()

        /** Locks belong to the process, so all that use this [folder] have to share them. */
        fun of(folder: String): Processes {
            lockOn(lock)
            try {
                return all.getOrPut(folder) { Processes(folder) }
            } finally {
                lockOff(lock)
            }
        }
    }
}
