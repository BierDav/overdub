package at.quickme.overdub.cli

import com.github.ajalt.clikt.core.PrintMessage
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.Writer

/**
 * Where recovery codes are shown and typed. Not standard input and output: those can lead to a
 * file, a log or a chat with an agent.
 */
internal interface Terminal {
    /** Shows [text] until somebody presses Enter. Then it is gone. */
    fun show(text: String)

    /** One line, null if nobody answers any more. */
    fun ask(question: String): String?

    companion object {
        fun open(): Terminal {
            val device = File(if (File.separatorChar == '\\') "CON" else "/dev/tty")
            return try {
                Device(device.reader().buffered(), device.writer())
            } catch (_: IOException) {
                throw PrintMessage(
                    "There is no terminal, so nobody could read or type the recovery codes. Run " +
                        "this yourself in one, not through a script or an agent.",
                    1,
                    true,
                )
            }
        }
    }

    /**
     * On the second screen that every terminal has: what was there does not stay in the window that
     * people scroll through.
     */
    private class Device(private val input: BufferedReader, private val output: Writer) : Terminal {
        override fun show(text: String) {
            onSecondScreen("$text\n\nPress Enter to go on.")
        }

        override fun ask(question: String): String? = onSecondScreen("$question\n\n> ")

        private fun onSecondScreen(text: String): String? {
            // also after Ctrl+C
            val leave = Thread { print(LEAVE) }
            Runtime.getRuntime().addShutdownHook(leave)
            try {
                print("$ENTER$text")
                return input.readLine()
            } finally {
                print(LEAVE)
                Runtime.getRuntime().removeShutdownHook(leave)
            }
        }

        private fun print(text: String) {
            output.write(text)
            output.flush()
        }

        private companion object {
            const val CLEAR = "\u001b[2J\u001b[H"
            const val ENTER = "\u001b[?1049h$CLEAR"
            const val LEAVE = "$CLEAR\u001b[?1049l"
        }
    }
}
