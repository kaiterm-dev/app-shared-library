package dev.kaiterm.shared.ai

import dev.kaiterm.shared.actions.hiddenFromHistory

/** What a captured command printed and whether it succeeded. */
data class AiCommandOutcome(val ok: Boolean, val output: String, val exitCode: Int)

private val oscSequence = Regex("\u001B\\][^\u0007]*(?:\u0007|\u001B\\\\)")
private val csiSequence = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")

/**
 * Runs one AI-approved command in the user's shell and reads its result back: [line] is what to type, wrapped so the output sits
 * between two markers and the exit status follows the second. Every platform builds and parses it the same way; each decides
 * how to hide the echo and when to give up.
 *
 * @param id a unique id for this command (letters and digits).
 */
class AiCommandCapture(command: String, id: String, clearLine: Boolean = true) {
    val startMarker = "\u001B]1337;KaiTermAIStart=$id\u0007"
    val endPrefix = "\u001B]1337;KaiTermAIEnd=$id:"
    private val endPattern = Regex("${Regex.escape(endPrefix)}(\\d+)")

    /** The command line to send, without the trailing carriage return. */
    val line: String = hiddenFromHistory(
        "printf '${if (clearLine) "\\r\\033[2K" else ""}\\033]1337;KaiTermAIStart=$id\\007'; ${nonInteractiveAiCommand(command)}; __kaiterm_ai_rc=\$?; " +
        "printf '\\033]1337;KaiTermAIEnd=$id:%s\\007' \"\$__kaiterm_ai_rc\""
    )

    /** The outcome once [terminalOutput] (everything seen since [line] was sent) contains the end marker, else null. */
    fun result(terminalOutput: String): AiCommandOutcome? {
        val match = endPattern.find(terminalOutput) ?: return null
        val endIndex = match.range.first
        val startIndex = terminalOutput.indexOf(startMarker).let { if (it >= 0) it + startMarker.length else 0 }
        val output = terminalOutput.substring(startIndex.coerceIn(0, endIndex), endIndex)
        val exitCode = match.groupValues[1].toIntOrNull() ?: 1
        return AiCommandOutcome(exitCode == 0, clean(output), exitCode)
    }

    /** Whatever output exists so far, for a command that never finished. */
    fun partial(terminalOutput: String): String = clean(terminalOutput)

    private fun clean(text: String): String = csiSequence.replace(oscSequence.replace(text, ""), "").trim().takeLast(12000)
}
