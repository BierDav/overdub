fun interface Listener { fun onEvent(n: Int) }
class Bus { val all = ArrayList<(Int) -> Unit>(); val own = ArrayList<Listener>()
  fun add(f: (Int) -> Unit) { all.add(f) }; fun remove(f: (Int) -> Unit) { all.remove(f) } }
class Screen(val bus: Bus, val name: String) {
  fun on(n: Int) {}
  fun start(n: Long, k: Int): String { val sum = n * 31 + k; bus.add(this::on); bus.own.add(Listener(this::on)); return "$sum<<|!>>" }
  fun stop(a: Double): String { val half = a / 3; bus.remove(this::on); bus.own.remove(Listener(this::on)); return "$half<<|?>>" }
}
fun same(s: Screen, x: Int): String { val y = x * 7L; val a = s::on; val b = s::on; return "${a == b} ${a.hashCode() == b.hashCode()} $y<<|.>>" }
fun result(): String { val b = Bus(); val s = Screen(b, "a"); val r = s.start(123456789012L, 5) + s.stop(2.5); return r + b.all.size + b.own.size + same(s, 3) + (s::on == Screen(b, "b")::on) }
