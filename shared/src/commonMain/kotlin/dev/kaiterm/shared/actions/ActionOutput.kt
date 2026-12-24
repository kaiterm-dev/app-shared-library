package dev.kaiterm.shared.actions

private val oscSequence = Regex("\u001B\\][^\u0007]*(?:\u0007|\u001B\\\\)")
private val csiSequence = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
private val exitLine = Regex("exit \\d+")

/**
 * What a runbook or fleet action printed, without the terminal noise: escape sequences, blank lines, the shell prompt lines and
 * the echo of [commands] are dropped. One cleaner for every app, so the same run shows the same output everywhere.
 */
fun cleanActionOutput(output: String, commands: List<String>): String {
    val echoes = commands.flatMap { it.lineSequence().toList() }.map(String::trim).filter(String::isNotBlank).toSet()
    return oscSequence.replace(output, "").replace("\r\n", "\n").replace('\r', '\n').lineSequence()
        .filterNot { line ->
            val plain = csiSequence.replace(line, "").trim()
            plain.isBlank() || plain in echoes || exitLine.matches(plain) || detectActionPrompt(plain) == ActionPromptType.Shell ||
                echoes.any { command -> plain.endsWith(command) && detectActionPrompt(plain.removeSuffix(command).trim()) == ActionPromptType.Shell }
        }.joinToString("\n").trim()
}
