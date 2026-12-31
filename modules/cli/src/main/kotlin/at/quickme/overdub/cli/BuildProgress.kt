package at.quickme.overdub.cli

import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Gradle runs one continuous build per checkout. Only its output reader writes this state.
 *
 * @param root the app may see what is wrong with the code in here. Null keeps it on this computer.
 */
internal class BuildProgress(
    root: File? = null,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    data class Run(
        val phase: String = "idle",
        val id: Long = 0,
        val stage: String = "prepare",
        val start: Long = 0,
        val expected: Long = 0,
        val errors: String = "",
    ) {
        fun token() =
            when (phase) {
                "building" -> "building:$id:$stage"
                "failed" -> "failed:$id"
                else -> phase
            }
    }

    val current = MutableStateFlow(Run())
    private val recent = ArrayDeque<Long>()

    /** Every target of the app repeats the errors of the code they share. */
    private val errors = LinkedHashSet<String>()
    private val rootUri = root?.canonicalFile?.run { "${toPath().toUri()}".trimEnd('/') + "/" }
    private val errorLog =
        GradleLog(verbose = false) { line ->
            if (rootUri != null)
                errors += line.removePrefix("e: ").replace(rootUri, "").replace(FOLDERS, "")
        }

    fun begin() {
        errors.clear()
        val id = current.value.id + 1
        val expected =
            when {
                id == 1L -> 8000L
                recent.isEmpty() -> 2500L
                else -> recent.sorted().let { (it[(it.size - 1) / 2] + it[it.size / 2]) / 2 }
            }
        current.value = Run("building", id, start = now(), expected = expected)
    }

    fun line(line: String) {
        val run = current.value
        errorLog.line(line)
        when {
            "Change detected, executing build" in line -> begin()
            line.startsWith("BUILD FAILED") ->
                current.value =
                    Run("failed", run.id, errors = errors.joinToString("\n").take(LONGEST_ERRORS))
            line.startsWith("BUILD SUCCESSFUL") -> {
                // Starting Gradle can cost more than the next several saves together.
                if (run.phase == "building" && run.id > 1) {
                    recent.addLast((now() - run.start).coerceIn(200L, 600_000L))
                    if (recent.size > 5) recent.removeFirst()
                }
                current.value = Run(id = run.id)
            }
            run.phase == "building" && line.startsWith("> Task :") -> {
                val task = line.removePrefix("> Task ").substringBefore(' ').substringAfterLast(':')
                if (task.startsWith("overdubMode") && run.stage == "prepare")
                    current.value = run.copy(stage = "compile")
                if (task.startsWith("overdubUpdate")) current.value = run.copy(stage = "package")
            }
        }
    }

    fun header(size: Int): ByteArray {
        val run = current.value
        val elapsed =
            if (run.phase == "building") (now() - run.start).coerceIn(0L, 86_400_000L) else 0
        return "ui/2 ${run.token()} $size $elapsed ${run.expected}\n".encodeToByteArray()
    }

    private companion object {
        /** Of a file outside of the project only the name is left. */
        val FOLDERS = Regex("file:///\\S*/")
        const val LONGEST_ERRORS = 2000
    }
}
