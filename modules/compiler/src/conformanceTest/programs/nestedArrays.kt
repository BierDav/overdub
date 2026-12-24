fun box(): String {
    val a: Array<Array<String>> = Array(2) { i -> Array(2) { j -> "$i$j" } }
    val b: Array<Array<Any>> = Array(2) { i -> Array(2) { j -> i + j } }
    val c: Array<Array<Int>?> = arrayOfNulls(2)
    c[0] = arrayOf(1)
    if (Board(2, 2) { i, j -> "$i$j" }.cells[1][0] != "10") return "board"
    return if (a[1][1] == "11" && b[1][1] == 2 && c[0]!![0] == 1) "OK" else "fail"
}

class Board(val width: Int, val height: Int, cell: (Int, Int) -> String) {
    val cells: Array<Array<String>> = Array(height) { i -> Array(width) { j -> cell(i, j) } }
}
