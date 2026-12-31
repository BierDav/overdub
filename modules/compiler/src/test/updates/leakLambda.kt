class Big { val a = ByteArray(1_000_000) }
var ref: java.lang.ref.WeakReference<Big>? = null
fun gone(): Boolean { for (i in 0 until 20) { System.gc(); Thread.sleep(10); if (ref!!.get() == null) return true }; return false }
suspend fun hold(b: Big, then: suspend () -> Unit): Int { val n = b.a.size; then(); return n }
suspend fun work(): String { val f: suspend (Big) -> Int = { b -> hold(b) { delay(30) } }
 return coroutineScope { val j = async { val b = Big(); ref = java.lang.ref.WeakReference(b); f(b) }; yield(); val g = gone(); "" + g + j.await() } + "<<old|new>>" }
fun result(): String = runBlocking { work() }
