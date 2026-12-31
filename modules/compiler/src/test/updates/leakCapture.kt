class Big { val a = ByteArray(5_000_000) }
var ref: java.lang.ref.WeakReference<Big>? = null
fun make(): Big = Big().also { ref = java.lang.ref.WeakReference(it) }
fun size(b: Big): Int = b.a.size
fun later(): () -> String { val n = size(make()); return { "<<old|new>>" + n } }
fun gone(): Boolean { var left = 20; while (left > 0 && held()) { System.gc(); Thread.sleep(20); left-- }; return !held() }
fun held(): Boolean = ref?.get() != null
fun result(): String { val f = later(); val g = gone(); return "" + g + f() }
