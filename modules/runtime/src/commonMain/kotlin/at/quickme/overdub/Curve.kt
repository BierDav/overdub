package at.quickme.overdub

/**
 * Whether [point] is on the curve P-256, uncompressed. A key with a typing mistake has the right
 * length, but fits to no signature at all. That would only be noticed when it is needed, and for
 * the backup key that is too late.
 *
 * Only public values, so it does not matter that the time depends on them.
 */
internal fun isOnCurve(point: ByteArray): Boolean {
    val x = numberAt(point, 1)
    val y = numberAt(point, 1 + SIZE)
    if (!isLess(x, P) || !isLess(y, P)) return false
    // y² = x³ - 3x + b
    val left = add(times(y, y), add(x, add(x, x)))
    return left.contentEquals(add(times(times(x, x), x), B))
}

private const val SIZE = 32
private const val WORDS = 8
private const val BITS = 32

/** Eight words, the lowest one first. */
private fun numberAt(bytes: ByteArray, start: Int) =
    LongArray(WORDS) { word ->
        val at = start + SIZE - 4 * (word + 1)
        (0 until 4).fold(0L) { number, i -> number shl 8 or (bytes[at + i].toLong() and 255) }
    }

private val P = numberAt(hex("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff"), 0)
private val B = numberAt(hex("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b"), 0)

private fun hex(text: String) = text.chunked(2) { it.toString().toInt(16).toByte() }.toByteArray()

private fun isLess(a: LongArray, b: LongArray): Boolean {
    val i = (WORDS - 1 downTo 0).firstOrNull { a[it] != b[it] } ?: return false
    return a[i] < b[i]
}

/** The sum of two numbers below [P], below [P] again. */
private fun add(a: LongArray, b: LongArray): LongArray {
    val sum = LongArray(WORDS)
    var carry = 0L
    for (i in 0 until WORDS) {
        carry += a[i] + b[i]
        sum[i] = carry and WORD
        carry = carry shr BITS
    }
    if (carry == 0L && isLess(sum, P)) return sum
    var borrow = 0L
    for (i in 0 until WORDS) {
        borrow += sum[i] - P[i]
        sum[i] = borrow and WORD
        borrow = borrow shr BITS
    }
    return sum
}

private fun times(a: LongArray, b: LongArray): LongArray {
    var product = LongArray(WORDS)
    for (bit in WORDS * BITS - 1 downTo 0) {
        product = add(product, product)
        if (a[bit / BITS] shr (bit % BITS) and 1L == 1L) product = add(product, b)
    }
    return product
}

private const val WORD = 0xffffffffL
