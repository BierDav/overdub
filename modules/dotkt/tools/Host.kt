@file:OptIn(at.quickme.overdub.OverdubCompilerApi::class)

package at.quickme.overdub.dotkt

import at.quickme.overdub.UpdateEvent
import at.quickme.overdub.Updates

object Host : at.quickme.overdub.OverdubHost() {
    override val hostId: String get() = ""
    override val nFns: Int get() = 0
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null

    /** What `OverdubApp.start` is in an app that Gradle builds. */
    fun start(
        directory: String,
        publicKeys: List<String>,
        server: String?,
        checkNow: Boolean = true,
        onEvent: (UpdateEvent) -> Unit = { println(it) },
    ) {
        Updates.start(this, directory, publicKeys, server, emptySet(), checkNow, onEvent)
    }
}
