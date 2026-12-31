class Box { <<|@Volatile >>var x = 0; var y = 1 }
object Reg { <<|@Volatile >>var hits = 2 }
<<|@Volatile >>var top = 7
fun work(b: Box): String { b.x += 5; Reg.hits++; top--; return "<<old|new>>" + b.x + b.y + Reg.hits + top }
fun result(): String = work(Box())
