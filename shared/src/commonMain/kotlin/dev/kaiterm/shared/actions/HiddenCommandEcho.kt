package dev.kaiterm.shared.actions

/** Removes the remote echo before bytes reach a terminal emulator or its transcript. */
class HiddenCommandEcho {
    private var command = ""
    private var completionMarker = ""
    private var replacement: String? = null
    private var discardUntilMarker = false
    private var discardPromptAfterMarker = false
    private var eraseLine = false
    private var echoStripped = false
    private var buffered = byteArrayOf()

    fun begin(
        value: String,
        marker: String = "",
        replacement: String? = null,
        discardUntilMarker: Boolean = false,
        discardPromptAfterMarker: Boolean = false,
        /** A suppressed command ends by erasing the prompt line it ran from, so its own prompt replaces it instead of repeating it. */
        eraseLine: Boolean = false
    ) {
        command = value.replace("\r", "").replace("\n", "")
        completionMarker = marker
        this.replacement = replacement
        this.discardUntilMarker = discardUntilMarker
        this.discardPromptAfterMarker = discardPromptAfterMarker
        this.eraseLine = eraseLine
        echoStripped = false
        buffered = byteArrayOf()
    }

    fun filter(data: ByteArray): ByteArray {
        if (command.isEmpty()) return data
        buffered += data
        val raw = buffered.decodeToString()
        if (completionMarker.isNotEmpty()) {
            val markerStart = raw.indexOf(completionMarker)
            val markerEnd = if (markerStart >= 0) raw.indexOf('\u0007', markerStart) else -1
            if (markerEnd >= 0) {
                val markerEndByte = raw.substring(0, markerEnd + 1).encodeToByteArray().size
                val tail = if (discardPromptAfterMarker) byteArrayOf() else buffered.copyOfRange(markerEndByte, buffered.size)
                val result = if (discardUntilMarker) {
                    (if (eraseLine) "\r\u001B[2K".encodeToByteArray() else byteArrayOf()) + tail
                } else {
                    // Keep command output, but remove the wrapper echo and its private completion marker.
                    val markerStartByte = raw.substring(0, markerStart).encodeToByteArray().size
                    val beforeMarker = buffered.copyOfRange(0, markerStartByte)
                    val visibleBeforeMarker = if (echoStripped) beforeMarker else stripEcho(beforeMarker) ?: beforeMarker
                    visibleBeforeMarker.dropLineBreakBeforePromptRedraw() + tail
                }
                clear()
                return result
            }
            if (buffered.size > 65536) buffered = buffered.takeLast(65536).toByteArray()
            if (discardUntilMarker || replacement == null) return byteArrayOf()
            // Show the command's output as it arrives, holding back only what may be the start of the completion marker.
            val boundary = if (markerStart >= 0) markerStart else raw.length - partialMarkerLength(raw)
            val boundaryByte = raw.substring(0, boundary).encodeToByteArray().size
            val ready = buffered.copyOfRange(0, boundaryByte)
            val shown = if (echoStripped) ready else stripEcho(ready) ?: return byteArrayOf()
            echoStripped = true
            buffered = buffered.copyOfRange(boundaryByte, buffered.size)
            val lineEndingLength = when {
                shown.size >= 2 && shown[shown.lastIndex - 1] == '\r'.code.toByte() && shown.last() == '\n'.code.toByte() -> 2
                shown.lastOrNull() == '\r'.code.toByte() -> 1
                else -> 0
            }
            if (!discardUntilMarker && replacement == null && lineEndingLength > 0) {
                buffered = shown.copyOfRange(shown.size - lineEndingLength, shown.size) + buffered
                return shown.copyOf(shown.size - lineEndingLength)
            }
            return shown
        }
        val result = stripEcho(buffered) ?: byteArrayOf()
        clear()
        return result
    }

    private fun partialMarkerLength(text: String): Int =
        (minOf(completionMarker.length - 1, text.length) downTo 1).firstOrNull { completionMarker.startsWith(text.takeLast(it)) } ?: 0

    private fun ByteArray.dropLineBreakBeforePromptRedraw(): ByteArray {
        val redraw = "\r\n\r\u001B[2K".encodeToByteArray()
        if (size < redraw.size || !copyOfRange(size - redraw.size, size).contentEquals(redraw)) return this
        return copyOfRange(0, size - redraw.size) + "\r\u001B[2K".encodeToByteArray()
    }

    /** Returns [data] without the command echo, or null while the echo may still be arriving and [data] must stay buffered. */
    private fun stripEcho(data: ByteArray): ByteArray? {
        val raw = data.decodeToString()
        if ("KaiTermAIStart=" in command) {
            val commandStart = raw.indexOf(command.trimStart())
            val lineEnd = raw.indexOf('\n', commandStart)
            if (commandStart >= 0 && lineEnd >= 0) {
                val start = raw.substring(0, commandStart).encodeToByteArray().size
                val end = raw.substring(0, lineEnd + 1).encodeToByteArray().size
                val lineEnding = if (raw.getOrNull(lineEnd - 1) == '\r') "\r\n" else "\n"
                return replacement?.let {
                    data.copyOfRange(0, start) + it.encodeToByteArray() + lineEnding.encodeToByteArray() + data.copyOfRange(end, data.size)
                } ?: data.copyOfRange(end, data.size)
            }
        }
        val visible = StringBuilder()
        val positions = mutableListOf<Int>()
        var offset = 0
        while (offset < raw.length) {
            val escape = terminalEscape.find(raw, offset)?.takeIf { it.range.first == offset }
            if (escape != null) {
                offset = escape.range.last + 1
                continue
            }
            when (val character = raw[offset]) {
                '\r' -> if (raw.getOrNull(offset + 1) != '\n') {
                    while (visible.lastOrNull() == ' ') {
                        visible.deleteAt(visible.lastIndex)
                        positions.removeAt(positions.lastIndex)
                    }
                }
                '\n' -> Unit
                '\b' -> if (visible.isNotEmpty()) { visible.deleteAt(visible.lastIndex); positions.removeAt(positions.lastIndex) }
                else -> { visible.append(character); positions.add(offset + 1) }
            }
            offset++
        }
        val exactMatch = visible.indexOf(command)
        val visibleCommand = command.trimStart()
        val match = exactMatch.takeIf { it >= 0 } ?: visible.indexOf(visibleCommand)
        if (match >= 0) {
            val matchedCommand = if (exactMatch >= 0) command else visibleCommand
            val start = if (match == 0) 0 else raw.substring(0, positions[match - 1]).encodeToByteArray().size
            val end = raw.substring(0, positions[match + matchedCommand.length - 1]).encodeToByteArray().size
            val result = replacement?.let {
                data.copyOfRange(0, start) + it.encodeToByteArray() + data.copyOfRange(end, data.size)
            } ?: data.copyOfRange(end, data.size)
            return result
        }
        val echoStart = replacement?.takeIf(String::isNotEmpty)?.let { raw.indexOf(it.take(16)) } ?: -1
        val echoEnd = if (echoStart >= 0) raw.indexOf('\n', echoStart) else -1
        if (echoEnd >= 0) {
            val wrapperStart = raw.indexOf(command.take(16)).takeIf { it in 0..echoStart } ?: echoStart
            val start = raw.substring(0, wrapperStart).encodeToByteArray().size
            val end = raw.substring(0, echoEnd + 1).encodeToByteArray().size
            val lineEnd = if (raw.getOrNull(echoEnd - 1) == '\r') "\r\n" else "\n"
            val result = data.copyOfRange(0, start) + replacement.orEmpty().encodeToByteArray() +
                lineEnd.encodeToByteArray() + data.copyOfRange(end, data.size)
            return result
        }
        // Wrapped or fragmented echoes must remain buffered until the full command arrives.
        // A newline with no echo before it is command output, not a fragment of the echo.
        if (('\n' !in raw && '\u0007' !in raw) || (visible.isNotEmpty() && command.startsWith(visible.toString().trimStart()))) {
            if (data.size <= maxOf(65536, command.length * 8)) return null
        }
        return data
    }

    fun clear() {
        command = ""
        completionMarker = ""
        replacement = null
        discardUntilMarker = false
        discardPromptAfterMarker = false
        eraseLine = false
        echoStripped = false
        buffered = byteArrayOf()
    }

    fun flush(): ByteArray {
        val result = buffered
        clear()
        return result
    }

    private companion object {
        val terminalEscape = Regex("\u001B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\u0007]*(?:\u0007|\u001B\\\\))")
    }
}
