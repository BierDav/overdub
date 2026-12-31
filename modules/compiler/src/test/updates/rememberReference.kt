class A(var p: Int) { fun m(x: Int) = p + x<<| + 1>>; fun save() {} }
val seen = ArrayList<Any>()
fun <T> remember(key: Any, make: () -> T): T { seen.add(key); return make() }
fun old(a: A) { remember(a::m) { 1 }; remember(a::p) { 2 } }
fun new(a: A) { remember(a::m) { 1 }; remember(a::p) { <<2|3>> } }
fun result(): String { val a = A(1); old(a); new(a); return "${seen.toSet().size} ${seen[0] == seen[2]} ${seen[1] == seen[3]} ${a.m(1)}" }
