package dev.kaiterm.shared.actions

/** One saved action as the runner sees it: [execution] is "remote" (typed into the shell) or "local" (run on this computer). */
data class StartupActionSpec(
    val name: String,
    val execution: String,
    val commands: List<ActionCommand>,
    val suppressOutput: Boolean = false
)

/** A local command the runner hands to the platform; [actionIndex] is only for messages. */
class LocalActionCommand(val command: String, val suppressOutput: Boolean, val actionIndex: Int, val actionName: String)

private class QueuedCommand(
    val actionIndex: Int,
    val actionName: String,
    val execution: String,
    val suppressOutput: Boolean,
    val command: ActionCommand
)

private val ansiEscape = Regex("\u001B\\[[0-?]*[ -/]*[@-~]")
private val usernamePrompt = Regex("(?i)(?:name|user(?:name)?)[^:]*:\\s*$")
private val passphrasePrompt = Regex("(?i)passphrase(?:\\s+for\\s+key)?[^:]*:\\s*$")
private val passwordPrompt = Regex("(?i)(?:^|[^a-z])password(?:\\s+for\\s+[^:]+)?\\s*:\\s*$")

/**
 * Prompt-detection state machine driving before/after-connection startup actions and saved actions over a remote shell:
 * password, passphrase and username auto-fill, hidden-command echo suppression, and inline exit-status markers between
 * commands. It is connector-agnostic, driven by a [write] callback and raw output fed to [filter], so the desktop
 * terminals and Android run the same logic.
 *
 * Not thread-safe: the caller serialises [filter], [enqueue], [beginHidden] and the tasks it gets back from [schedule]
 * (run the scheduled task under the same lock or on the same thread).
 */
class ActionRunner(
    startupActions: List<StartupActionSpec>,
    passwords: List<String>,
    usernames: List<String>,
    keyPassphrases: List<String>,
    private val write: (String) -> Unit,
    /** Runs a local command and returns its exit code, passing any output to the callback; mobile devices have none. */
    private val runLocal: (LocalActionCommand, (String) -> Unit) -> Int,
    /** Runs [task] after [delayMillis]; must be serialised with the other calls (see above). */
    private val schedule: (delayMillis: Long, task: () -> Unit) -> Unit,
    private val newId: () -> String,
    /** Pause between one command finishing and the next being sent (the "Command stagger" setting). */
    var commandStaggerMillis: Long = 0,
    /** A Password step is only sent once a password prompt is showing; if none appears in this long the action fails. */
    private val passwordPromptTimeoutMillis: Long = 30_000
) {
    private val passwords = passwords.iterator()
    private val usernames = usernames.iterator()
    private val keyPassphrases = keyPassphrases.iterator()
    private val queue = startupActions.flatMapIndexed { actionIndex, action ->
        action.commands.map { QueuedCommand(actionIndex, action.name, action.execution, action.suppressOutput, it) }
    }.toMutableList()
    private val hiddenCommandEcho = HiddenCommandEcho()
    private var commandIndex = 0
    var shellReady = false
        private set
    private var pendingCommand: QueuedCommand? = null
    private var statusMarker: String? = null
    private var actionsFinished = queue.isEmpty()
    // Set right after we send a command whose own echo could contain a trailing '$'/'#' (e.g. shell syntax like "$value")
    // that would otherwise false-match the shell prompt mid-echo and trigger a premature status probe. Cleared once a
    // newline shows up in the echo.
    private var awaitingEcho = false
    private var passwordInputPending = false
    private var promptBuffer = ""
    // A hidden step shows its command in place of the Enter the user never sees; a password step shows a line break.
    // The first line break the remote sends back (the echo's, or the program's) is dropped so it is not shown twice.
    private var pendingOutput = ""
    private var swallowLineBreak = false
    // The prompt after the previous marked command was dropped, so a suppressed command must not erase the line before showing its own.
    private var promptDropped = false
    private var advanceScheduled = false
    private var passwordTimeoutIndex = -1

    /** Output of a local action. */
    var onLocalActionOutput: (String) -> Unit = {}
    var onShellReady: () -> Unit = {}
    /** Called once when the queue empties (code 0) or a command fails; [reason] is blank on success. */
    var onActionsFinished: (Int, String) -> Unit = { _, _ -> }
    /** The command that was running when the actions failed, for messages. */
    var failedCommand: String = ""
        private set

    fun beginHidden(command: String, marker: String = "", replacement: String? = null, discardUntilMarker: Boolean = false, eraseLine: Boolean = false) =
        hiddenCommandEcho.begin(command, marker, replacement, discardUntilMarker, eraseLine = eraseLine)

    /** Feeds one chunk of raw terminal output in; returns what should reach the visible terminal (hidden echoes stripped). */
    fun filterText(raw: String): String = filter(raw.encodeToByteArray()).decodeToString()

    fun filter(raw: ByteArray): ByteArray {
        val queuedOutput = pendingOutput
        pendingOutput = ""
        var filtered = hiddenCommandEcho.filter(raw)
        if (swallowLineBreak && filtered.isNotEmpty()) {
            swallowLineBreak = false
            filtered = filtered.decodeToString().removePrefix("\r\n").removePrefix("\n").removePrefix("\r").encodeToByteArray()
        }
        promptBuffer = (promptBuffer + ansiEscape.replace(raw.decodeToString(), "")).takeLast(2000)
        val line = promptBuffer.replace('\r', '\n').lineSequence().filter(String::isNotBlank).lastOrNull().orEmpty()
        val prompt = detectActionPrompt(line)
        // A credential prompt waits for input, so it is the unterminated tail of the output, never a banner line followed by more.
        val atPromptTail = !promptBuffer.endsWith('\n') && !promptBuffer.endsWith('\r')
        if (passwordInputPending && statusMarker?.let { filtered.decodeToString().contains(it) } == true) {
            passwordInputPending = false
        } else if (passwordInputPending && prompt != null) {
            filtered += hiddenCommandEcho.flush()
            passwordInputPending = false
        }
        // Both send sites reset promptBuffer to "" right before setting awaitingEcho, so seeing a newline here means the
        // line we just sent has been submitted. Also give up once promptBuffer hits its cap, in case a newline never shows up.
        val echoCompleted = awaitingEcho && (promptBuffer.contains('\n') || promptBuffer.length >= 2000)
        if (echoCompleted) awaitingEcho = false
        when {
            !shellReady && atPromptTail && usernamePrompt.containsMatchIn(line) && usernames.hasNext() -> { write(usernames.next() + "\r"); promptBuffer = "" }
            !shellReady && atPromptTail && passphrasePrompt.containsMatchIn(line) && keyPassphrases.hasNext() -> { write(keyPassphrases.next() + "\r"); promptBuffer = "" }
            !shellReady && atPromptTail && passwordPrompt.containsMatchIn(line) && !line.contains("passphrase", true) && passwords.hasNext() -> { write(passwords.next() + "\r"); promptBuffer = "" }
            // Still mid-way through echoing a command we just sent: a chunk boundary right after a literal '$'/'#' inside
            // that echo must not look like a real shell prompt.
            awaitingEcho -> Unit
            advanceScheduled -> Unit // waiting out the command stagger; the scheduled advance sends the next command
            statusMarker != null -> {
                // When the status arrives, readCommandStatus sends the next command and the marker changes: the prompt on
                // screen then belongs to the finished command, not to a shell the new one opened.
                val marker = statusMarker
                readCommandStatus()
                // A Password step answers a prompt the previous command raised: wait until that prompt is actually on
                // screen (input typed before it appears is often flushed by the program, e.g. sudo).
                if (statusMarker != null && queue.getOrNull(commandIndex)?.command?.mode == ActionCommandMode.Password) {
                    if (prompt == ActionPromptType.Password) advance() else schedulePasswordPromptTimeout(commandIndex)
                } else if (statusMarker == marker && atPromptTail && prompt == ActionPromptType.Shell) {
                    // The command opened an interactive shell (such as su -) and we are at its prompt: continue inside it. The
                    // command's own status marker will only appear when that shell exits, and nothing waits for it any more.
                    statusMarker = null
                    pendingCommand = null
                    advance()
                }
            }
            prompt == ActionPromptType.Shell -> {
                if (!shellReady) { shellReady = true; onShellReady() }
                pendingCommand = null
                advance()
            }
            shellReady -> if (pendingCommand != null && prompt != null) {
                pendingCommand = null
                advance()
            }
        }
        return queuedOutput.encodeToByteArray() + filtered + pendingOutput.encodeToByteArray().also { pendingOutput = "" }
    }

    /** Drops everything still queued or in flight (a cancelled run), so the next [enqueue] starts clean. */
    fun abort() {
        actionsFinished = true
        commandIndex = queue.size
        pendingCommand = null
        statusMarker = null
        awaitingEcho = false
        passwordInputPending = false
        hiddenCommandEcho.clear()
    }

    /** Forgets any command echo being hidden (the connection was replaced). */
    fun clearHidden() = hiddenCommandEcho.clear()

    /** Queues one more action behind whatever is running; it starts as soon as the shell is idle. */
    fun enqueue(name: String, execution: String, commands: List<ActionCommand>) {
        queue.addAll(commands.map { QueuedCommand(queue.size, name, execution, false, it) })
        if (commandIndex < queue.size) actionsFinished = false
        if (shellReady && pendingCommand == null && statusMarker == null) runNextCommand()
    }

    private fun QueuedCommand?.isHidden() = this != null && (suppressOutput || command.mode != ActionCommandMode.Text)

    private fun showLineBreak(output: String = "") {
        pendingOutput += output + "\r\n"
        swallowLineBreak = true
    }

    private fun markedCommand(command: String): Pair<String, String> {
        val id = newId().replace("-", "")
        val marker = "\u001B]1337;KaiTermStatus=$id:"
        val separator = if (command.trimEnd().lastOrNull() in setOf(';', '&')) " " else "; "
        return hiddenFromHistory("$command${separator}__kaiterm_rc=\$?; printf '\\033]1337;KaiTermStatus=$id:%s\\007' \"\$__kaiterm_rc\"") to marker
    }

    private fun readCommandStatus() {
        val marker = statusMarker ?: return
        val match = Regex("${Regex.escape(marker)}(\\d+)").find(promptBuffer) ?: return
        val remainingOutput = promptBuffer.substring(match.range.last + 1)
        if (detectActionPrompt(remainingOutput) != ActionPromptType.Shell) return
        val code = match.groupValues[1].toIntOrNull() ?: 1
        statusMarker = null
        promptBuffer = remainingOutput
        if (code != 0) finishActions(code, "Remote command exited with code $code.") else { pendingCommand = null; advance() }
    }

    private fun finishActions(code: Int, reason: String = "") {
        if (actionsFinished) return
        actionsFinished = true
        val failed = pendingCommand
        failedCommand = failed?.command?.command.orEmpty()
        pendingCommand = null
        statusMarker = null
        awaitingEcho = false
        commandIndex = queue.size
        if (reason.isNotBlank()) onLocalActionOutput("Action \"${failed?.actionName.orEmpty()}\" failed: $reason")
        onActionsFinished(code, reason)
    }

    private fun schedulePasswordPromptTimeout(index: Int) {
        if (passwordTimeoutIndex == index) return
        passwordTimeoutIndex = index
        schedule(passwordPromptTimeoutMillis) {
            if (commandIndex == index && statusMarker != null && !advanceScheduled) {
                finishActions(1, "Password input was not sent because no password or passphrase prompt is waiting.")
            }
        }
    }

    // Sends the next command, after the command stagger when one has already run (never before the first).
    private fun advance() {
        val delay = if (commandIndex > 0 && commandIndex < queue.size) commandStaggerMillis else 0L
        if (delay <= 0) { runNextCommand(); return }
        if (advanceScheduled) return
        advanceScheduled = true
        schedule(delay) {
            try {
                runNextCommand()
            } catch (_: Exception) {
                // the connection may have closed meanwhile
            } finally {
                advanceScheduled = false
            }
        }
    }

    private fun runNextCommand() {
        while (commandIndex < queue.size) {
            val pending = queue[commandIndex]
            if (pending.execution == "local") {
                val result = runLocal(LocalActionCommand(pending.command.command, pending.suppressOutput, pending.actionIndex, pending.actionName), onLocalActionOutput)
                commandIndex++
                promptBuffer = ""
                if (result != 0) {
                    pendingCommand = pending
                    finishActions(result, "Local command exited with code $result.")
                    return
                }
                continue
            }
            val command = pending.command.command
            commandIndex++
            promptBuffer = ""
            if (pending.command.mode == ActionCommandMode.Password) {
                beginHidden(command)
                passwordInputPending = true
                showLineBreak()
                promptDropped = false
                write(command + "\r")
                if (statusMarker == null) pendingCommand = pending
                return
            }
            val (input, marker) = markedCommand(command)
            statusMarker = marker
            pendingCommand = pending
            val nextHidden = queue.getOrNull(commandIndex).isHidden()
            hiddenCommandEcho.begin(
                input,
                marker,
                command.takeIf { pending.command.mode == ActionCommandMode.Text },
                discardUntilMarker = pending.suppressOutput,
                discardPromptAfterMarker = nextHidden,
                eraseLine = pending.suppressOutput && !promptDropped
            )
            promptDropped = nextHidden
            if (pending.command.mode == ActionCommandMode.Hidden && !pending.suppressOutput) showLineBreak("Executing ${pending.actionName}")
            write(input + "\r")
            awaitingEcho = true
            return
        }
        finishActions(0)
    }
}
