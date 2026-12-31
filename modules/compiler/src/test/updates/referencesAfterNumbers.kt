class Bus { val all = ArrayList<() -> Unit>(); fun add(f: () -> Unit) { all.add(f) }; fun remove(f: () -> Unit) { all.remove(f) } }
fun use(a: Long, b: Long, c: Long, d: Long) = a + b + c + d
class Screen(val bus: Bus) {
  fun on() {}
  fun start(n: Long): String { val s = "" + use(n * 3, n * 5, n * 7, n * 11); bus.add(this::on); return s<<| + "!">> }
  fun stop(n: Long): String { val s = "" + use(n * 13, n * 17, n * 19, n * 23); bus.remove(this::on); return s<<| + "?">> }
}
fun result(): String { val b = Bus(); val s = Screen(b); return s.start(1234567L) + s.stop(7654321L) + b.all.size }
