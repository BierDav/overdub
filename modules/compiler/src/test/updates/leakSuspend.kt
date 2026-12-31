suspend fun work(): String {
    val big = ByteArray(5_000_000)
    val ref = java.lang.ref.WeakReference(big)
    val n = big.size
    yield()
    for (i in 0 until 20) { System.gc(); Thread.sleep(20); if (ref.get() == null) break }
    return "<<old|new>>" + n + if (ref.get() == null) " collected" else " still held"
}
fun result(): String = runBlocking { work() }
