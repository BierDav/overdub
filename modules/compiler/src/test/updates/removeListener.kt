class Bus { val all = ArrayList<(Int) -> Unit>(); fun add(f: (Int) -> Unit) { all.add(f) }; fun remove(f: (Int) -> Unit) { all.remove(f) } }
class Screen(val bus: Bus) { var seen = 0; fun on(x: Int) { seen += x }
 fun start() { bus.add(this::on) }
 fun stop() { bus.remove(this::on)<<|; seen += 100>> } }
fun result(): String { val b = Bus(); val s = Screen(b); s.start(); b.all.forEach { it(1) }; s.stop(); b.all.forEach { it(1) }; return "${s.seen} ${b.all.size}" }
