fun unsigned(vararg a: UInt) = a.size

fun bytes(vararg a: UByte) = a.size

fun plain(vararg a: Int) = a.size

fun box(): String {
    val sizes = listOf(unsigned(), unsigned(1u, 2u), bytes(), bytes(3u), plain())
    return if (sizes == listOf(0, 2, 0, 1, 0)) "OK" else sizes.toString()
}
