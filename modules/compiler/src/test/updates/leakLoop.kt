class Big { val a = ByteArray(5_000_000) }
var ref: java.lang.ref.WeakReference<Big>? = null
fun make(): Big = Big().also { ref = java.lang.ref.WeakReference(it) }
fun size(more: Int, b: Big): Int = b.a.size + more
fun held(): Boolean = ref?.get() != null
fun result(): String {
    val n = size(<<1|2>>, make())
    var left = 20
    while (left > 0 && held()) { System.gc(); Thread.sleep(20); left-- }
    return "" + n + if (held()) " still held" else " collected"
}
