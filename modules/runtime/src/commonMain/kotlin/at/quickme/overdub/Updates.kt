package at.quickme.overdub

/**
 * Keeps updates on the device, and goes back to the last version that worked if one crashes.
 *
 * Call [start] before anything else in the app, and [worked] as soon as its UI has been there for a
 * moment. [download] fetches the next update, which is used from the next start on.
 *
 * An update that has never worked is gone after one crash, or after two starts that did not come as
 * far as [worked]. One that has worked before is gone after three such runs in a row. Then the app
 * uses the last update that worked, or runs as it was shipped.
 *
 * Nothing in here throws because of an update, a server or a full disk: the app has to go on.
 * [problem] says what was wrong.
 */
object Updates {
    private var store: UpdateStore? = null

    /**
     * Installs the current update. Only the first call in a process does something.
     *
     * @param directory where the app may keep files that stay, such as `filesDir` on Android and
     *   Application Support on iOS. Overdub makes a folder of its own in it.
     * @param publicKey the one that `overdub keygen` printed
     * @param withUi false if this process may never show a UI, for example because Android started
     *   it for a push message, or iOS for a background task. Then call [opened] when the UI starts.
     *   Without that, a start that never shows a UI looks like one that did not work.
     */
    fun start(directory: String, publicKey: String, host: OverdubHost, withUi: Boolean = true) {
        if (store != null) return
        val new = UpdateStore(Folder("$directory/overdub"), publicKey, host)
        store = new
        new.start(withUi)
    }

    /** From now on this start has to come as far as [worked]. Only needed without `withUi`. */
    fun opened() {
        store?.opened()
    }

    /** The app runs and shows its UI. */
    fun worked() {
        store?.worked()
    }

    /**
     * Asks for the current update and keeps it for the next start. Takes as long as the network
     * does, so call it on a background thread, and early: an update that repairs a crash has to
     * arrive before the crash.
     *
     * @param server the address of the folder that `overdub publish` writes. Use HTTPS.
     * @return whether there is something new
     */
    fun download(server: String): Boolean = store?.download(server) ?: false

    /**
     * Like [download] for apps that fetch the file of an update in their own way.
     *
     * @return whether it is new and good. If so, it is used from the next start on.
     */
    fun accept(update: ByteArray): Boolean = store?.accept(update) ?: false

    /** Why the app went back or refused an update, for your logs. Null if all is well. */
    val problem: String?
        get() = store?.problem
}
