class Big { val a = ByteArray(5_000_000) }
suspend fun use(b: Big): Int { val n = b.a.size; delay(300); return n }
suspend fun work(): String {
    var ref: java.lang.ref.WeakReference<Big>? = null
    val out = coroutineScope {
        val j = async { val b = Big(); ref = java.lang.ref.WeakReference(b); use(b) }
        yield(); yield()
        for (i in 0 until 10) { System.gc(); Thread.sleep(10); if (ref!!.get() == null) break }
        val s = if (ref!!.get() == null) " collected" else " still held"
        "" + j.await() + s
    }
    return "<<old|new>>" + out
}
fun result(): String = runBlocking { work() }
