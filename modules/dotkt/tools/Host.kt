package at.quickme.overdub.dotkt
object Host : at.quickme.overdub.OverdubHost() {
    override val hostId: String get() = ""
    override val nFns: Int get() = 0
    override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) {}
    override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any? = null
}
