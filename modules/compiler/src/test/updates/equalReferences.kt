class A(val p: Int) { fun m(x: Int) = p + x; fun n() = 1 }
fun top() = 1
fun result(): String { val a = A(1); val b = A(1); val m = a::m
 val f: (Int) -> Int = a::m; val g: (Int) -> Int = a::m
 return "${m == a::m} ${f == g} ${f == m} ${f.hashCode() == g.hashCode()} ${m == b::m} ${::top == ::top} ${A::p == A::p} ${a::p == a::p} ${a::p == b::p} ${::A == ::A} ${A::n == A::n} <<0|1>>" }
