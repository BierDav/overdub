package at.quickme.overdub.compiler

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class ReleasedFailuresTest {
    @Test
    fun `every entry is a test`() {
        val gone =
            ReleasedFailures.LIST.filter { (type, test) ->
                val methods = Class.forName("${javaClass.packageName}.$type").methods
                methods.none { it.name == test } && !File("src/test/updates/$test.kt").isFile
            }
        assertEquals(emptyList(), gone)
    }
}
