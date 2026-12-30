val log = ArrayList<String>()
<<|object Bad { init { log.add("init"); error("no") }; val x = 1 }>>
fun read(): String = <<"old"|try { "" + Bad.x } catch (e: Throwable) { e.toString() + "/" + e.cause.toString().substringBefore(" [in") }>>
fun result(): String = read() + read() + log
