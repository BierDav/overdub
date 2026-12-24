package work

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

// Each of these runs natively, and interpreted when an update contains this package. They return
// something so that no compiler can leave the work out.

/** Nothing but calls: the worst case for the check at the start of every function. */
fun calls(n: Int = 24): Int = if (n < 2) n else calls(n - 1) + calls(n - 2)

/** Nothing but arithmetic: the worst case for the interpreter. */
fun arithmetic(): Int {
    var x = 1
    for (i in 1..200_000) x = x * 31 + (i xor (x ushr 3))
    return x
}

data class Order(val id: Int, val customer: String, val cents: Int, val isPaid: Boolean)

/** What apps do with their data: filter, sort, group and add up 1,000 objects. */
fun lists(): Int {
    val orders = List(1_000) { Order(it, "Customer ${it % 50}", (it * 7919) % 10_000, it % 3 != 0) }
    return orders
        .filter { it.isPaid && it.cents > 500 }
        .sortedByDescending { it.cents }
        .groupBy { it.customer }
        .mapValues { (_, all) -> all.sumOf { it.cents } }
        .maxOf { it.value }
}

/** 1,000 lines of text. */
fun texts(): Int {
    val out = StringBuilder()
    for (i in 1..1_000) out.append("Order $i: ").append(price(i * 37)).append('\n')
    return out.toString().hashCode()
}

private fun price(cents: Int) = "${cents / 100}.${(cents % 100).toString().padStart(2, '0')} €"

/** What a list of 100 rows looks like to Compose, without layout and drawing. */
class Rows {
    var selected by mutableIntStateOf(0)
}

@Composable
fun RowsContent(rows: Rows, text: @Composable (String) -> Unit) {
    for (i in 0 until 100) RowContent(i, i == rows.selected % 100, rows.selected, text)
}

@Composable
fun RowContent(index: Int, isSelected: Boolean, version: Int, text: @Composable (String) -> Unit) {
    text("Row $index")
    text(if (isSelected) "selected" else "version $version")
}

/** For updates that crash or hang. */
fun answer(): Int = 42
