package dev.kaiterm.shared.database

import dev.kaiterm.shared.ssh.TerminalSession
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.Socket
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.sql.Types
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

/** SQL monitor using the same byte stream contract as SSH terminals. */
class DatabaseTerminalSession private constructor(
    private val connection: Connection,
    private val socket: Socket,
    private var database: String
) : TerminalSession {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    // Unlimited: output is bounded by the statements run, and a full queue used to end the session mid-script when the UI fell behind.
    private val outputQueue = Channel<ByteArray>(Channel.UNLIMITED)
    override val output: Flow<ByteArray> = outputQueue.receiveAsFlow()
    private val closedEvents = MutableSharedFlow<Unit>(replay = 1)
    override val closed: Flow<Unit> = closedEvents.asSharedFlow()
    private val stopped = AtomicBoolean(false)
    private val inputQueue = Channel<ByteArray>(256)
    private val queryLock = Mutex()
    @Volatile private var busy = false
    private var line = ""
    private var pending = ""
    private var cursor = 0
    private var delimiter = ";"
    private var warnings = false
    private val history = mutableListOf<String>()
    private var historyIndex = 0
    var selectSource: (suspend () -> String?)? = null
    var selectTee: (suspend () -> java.io.OutputStream?)? = null
    private var tee: java.io.OutputStream? = null

    init {
        emit("Welcome to the KaiTerm MySQL monitor.\r\nCommands end with ;, \\g, or \\G. Type help; for help.\r\n${prompt()}")
        scope.launch {
            for (data in inputQueue) {
                if (stopped.get()) break
                try {
                    receive(data.toString(Charsets.UTF_8))
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    emit("\r\nERROR: ${error.message}\r\n${prompt()}")
                }
            }
        }
        scope.launch {
            while (isActive && !stopped.get()) {
                delay(30_000)
                if (!queryLock.tryLock()) continue
                try {
                    if (!connection.isValid(30)) close()
                } catch (error: Exception) {
                    emit("\r\n${error.message}\r\n")
                    close()
                } finally {
                    queryLock.unlock()
                }
            }
        }
    }

    override suspend fun write(data: ByteArray) {
        if (stopped.get()) return
        when {
            data.contentEquals(byteArrayOf(3)) && busy -> { emit("^C\r\n"); close() }
            data.contentEquals(byteArrayOf(4)) && !busy && line.isEmpty() && pending.isEmpty() -> close()
            else -> inputQueue.send(data.copyOf())
        }
    }

    private suspend fun receive(data: String) {
        when (data) {
            "\u0003" -> { line = ""; pending = ""; cursor = 0; emit("^C\r\n${prompt()}"); return }
            "\u000c" -> { emit("\u001b[2J\u001b[H"); redraw(); return }
            "\u001b[A", "\u001bOA" -> { if (historyIndex > 0) replace(history[--historyIndex]); return }
            "\u001b[B", "\u001bOB" -> { if (historyIndex < history.size) { historyIndex++; replace(history.getOrElse(historyIndex) { "" }) }; return }
            "\u001b[D", "\u001bOD" -> { cursor = (cursor - 1).coerceAtLeast(0); redraw(); return }
            "\u001b[C", "\u001bOC" -> { cursor = (cursor + 1).coerceAtMost(line.length); redraw(); return }
            "\u001b[H", "\u001bOH", "\u001b[1~", "\u001b[7~" -> { cursor = 0; redraw(); return }
            "\u001b[F", "\u001bOF", "\u001b[4~", "\u001b[8~" -> { cursor = line.length; redraw(); return }
            "\u001b[3~" -> { if (cursor < line.length) line = line.removeRange(cursor, cursor + 1); redraw(); return }
        }
        if (data.startsWith('\u001b')) return
        for (character in data.replace("\r\n", "\n")) {
            if (stopped.get()) return
            when (character) {
                '\r', '\n' -> submit()
                '\u007f', '\b' -> if (cursor > 0) { line = line.removeRange(cursor - 1, cursor); cursor--; redraw() }
                else -> if (character >= ' ') { line = line.substring(0, cursor) + character + line.substring(cursor); cursor++; redraw() }
            }
        }
    }

    private fun prompt() = if (pending.isNotBlank()) "    -> " else if (database.isBlank()) "mysql> " else "mysql [$database]> "
    private fun replace(value: String) { pending = ""; line = value.replace('\n', ' '); cursor = line.length; redraw() }
    private fun statementTerminator(text: String) = listOf("\\G$delimiter", "\\g$delimiter", "\\G", "\\g", delimiter)
        .firstOrNull { it.isNotEmpty() && text.endsWith(it) }
        ?.takeUnless { sqlEndsInsideQuoteOrComment(text.dropLast(it.length)) }
    private fun redraw() {
        emit("\r\u001b[2K${prompt()}$line" + if (cursor < line.length) "\u001b[${line.length - cursor}D" else "", log = false)
    }

    private suspend fun submit() {
        val text = (pending + line).trim()
        val terminator = statementTerminator(text)
        line = ""; cursor = 0
        emit("\r\n")
        when {
            text.isEmpty() -> pending = ""
            text.matches(Regex("(?i)(exit|quit|\\\\q)\\s*;?")) -> { close(); return }
            text.matches(Regex("(?i)(clear|\\\\c)\\s*;?")) -> pending = ""
            text.matches(Regex("(?i)(help|\\\\h|\\\\\\?)\\s*;?")) -> {
                pending = ""
                emit("delimiter, source (\\.), warnings (\\W), nowarning (\\w), use (\\u), status (\\s), tee (\\T), notee (\\t), connect (\\r), quit.\r\nCtrl+C interrupts; Ctrl+D disconnects.\r\n")
            }
            text.startsWith("delimiter ", true) -> { delimiter = text.substringAfter(' ').trim(); pending = "" }
            text in listOf("warnings", "warnings;", "\\W") -> { warnings = true; pending = "" }
            text in listOf("nowarning", "nowarning;", "\\w") -> { warnings = false; pending = "" }
            text.matches(Regex("(?i)(connect|\\\\r)\\s*;?")) -> { emit("Press Enter to reconnect.\r\n"); close(); return }
            text.startsWith("source", true) || text.startsWith("\\.") -> {
                pending = ""
                val source = selectSource?.invoke()
                if (source != null) {
                    require(source.toByteArray().size <= 32 * 1024 * 1024) { "SQL source files cannot exceed 32 MB." }
                    for (sourceLine in source.lines()) { if (stopped.get()) break; line = sourceLine; submit() }
                    if (pending.isNotBlank()) emit("ERROR: Incomplete statement at end of source file.\r\n")
                }
            }
            text.matches(Regex("(tee|\\\\T)(\\s.*)?")) -> { pending = ""; tee?.close(); tee = selectTee?.invoke() }
            text in listOf("notee", "notee;", "\\t") -> { pending = ""; tee?.close(); tee = null }
            text.matches(Regex("(?i)(status|\\\\s)\\s*;?")) -> { pending = ""; execute("SELECT CONNECTION_ID() AS Connection, DATABASE() AS Database, CURRENT_USER() AS Current_user, VERSION() AS Server_version") }
            text.startsWith("use ", true) || text.startsWith("\\u ") -> {
                pending = ""
                val name = text.substringAfter(' ').trim().removeSuffix(";").trim().removeSurrounding("`")
                if (execute("USE `${name.replace("`", "``")}`")) database = name
            }
            terminator != null -> {
                pending = ""
                history.add(text); historyIndex = history.size
                execute(text.dropLast(terminator.length), terminator.startsWith("\\G"))
            }
            else -> pending = "$text\n"
        }
        if (!stopped.get()) emit(prompt())
    }

    // Mirrors redraw()'s log=false: interactive typing never logs the raw command line to tee either,
    // only submit()'s blank newline and execute()'s own result output do.
    fun echoCommand(sql: String) = emit("$sql\r\n", log = false)

    suspend fun execute(sql: String, vertical: Boolean = false): Boolean = queryLock.withLock {
        if (stopped.get()) return@withLock false
        busy = true
        try {
            connection.createStatement().use { statement ->
                var started = System.nanoTime()
                var isResultSet = statement.execute(sql, Statement.RETURN_GENERATED_KEYS)
                // A multi-statement batch yields one result per statement: walk them all, like the mysql client.
                while (true) {
                    val elapsed = "%.2f".format(java.util.Locale.ROOT, (System.nanoTime() - started) / 1e9)
                    if (isResultSet) statement.resultSet.use { render(it, vertical, elapsed) }
                    else if (statement.updateCount == -1) break
                    else {
                        emit("Query OK, ${statement.updateCount} rows affected ($elapsed sec)\r\n")
                        statement.generatedKeys.use { if (it.next()) emit("Generated key: ${it.getString(1)}\r\n") }
                    }
                    started = System.nanoTime()
                    isResultSet = statement.moreResults
                }
                if (warnings && !sql.trimStart().startsWith("SHOW WARNINGS", true)) {
                    connection.createStatement().use { warningStatement -> warningStatement.executeQuery("SHOW WARNINGS").use { render(it, false, "0.00") } }
                }
            }
            true
        } catch (error: SQLException) {
            if (!stopped.get()) emit("ERROR ${error.errorCode} (${error.sqlState}): ${error.message}\r\n")
            if (error.sqlState?.startsWith("08") == true) close()
            false
        } finally { busy = false }
    }

    private fun render(result: ResultSet, vertical: Boolean, elapsed: String) {
        val metadata = result.metaData
        val names = (1..metadata.columnCount).map(metadata::getColumnLabel)
        val rows = mutableListOf<List<String>>()
        while (result.next()) {
            rows += (1..metadata.columnCount).map { column ->
                when (metadata.getColumnType(column)) {
                    Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> result.getBytes(column)?.joinToString("", "0x") { "%02x".format(it.toInt() and 255) } ?: "NULL"
                    else -> result.getString(column)?.replace("\r", "\\r")?.replace("\n", "\\n")?.replace("\t", "\\t") ?: "NULL"
                }
            }
        }
        emit(DatabaseResultFormatter.format(names, rows, vertical, elapsed))
    }

    private fun emit(text: String, log: Boolean = true) {
        if (!outputQueue.trySend(text.toByteArray()).isSuccess && !stopped.get()) {
            scope.launch { close() }
            return
        }
        if (log) runCatching { tee?.write(text.toByteArray()); tee?.flush() }.onFailure {
            tee = null
            if (!outputQueue.trySend("\r\nERROR: Could not write output log: ${it.message}\r\n".toByteArray()).isSuccess && !stopped.get()) {
                scope.launch { close() }
            }
        }
    }

    override suspend fun resize(columns: Int, rows: Int) = Unit
    override suspend fun close() {
        if (!stopped.compareAndSet(false, true)) return
        socket.close() // Also interrupts a blocked query or keepalive without waiting for the JDBC lock.
        inputQueue.close()
        runCatching { tee?.close() }; tee = null
        closedEvents.emit(Unit)
        scope.cancel()
        runCatching { connection.close() }
    }

    companion object {
        suspend fun connect(params: DatabaseParams, forwardPort: Int? = null): DatabaseTerminalSession = withContext(Dispatchers.IO) {
            val properties = Properties().apply {
                setProperty("user", params.username); setProperty("password", params.password)
                setProperty("sslMode", when (params.tlsMode) { "disabled" -> "disable"; "trust" -> "trust"; else -> "verify-full" })
                params.certificate?.let { setProperty("serverSslCert", it) }
                setProperty("fallbackToSystemTrustStore", "true")
                setProperty("connectTimeout", (params.timeoutSeconds.toLong() * 1000).toString())
                setProperty("tcpKeepAlive", "true")
                setProperty("allowMultiQueries", "true") // `select 1; select 2;` runs as one batch; execute() renders every result
                setProperty("allowLocalInfile", "false")
                setProperty("socketFactory", DatabaseSocketFactory::class.java.name)
            }
            // Reject JDBC URL syntax in a host supplied by a saved connection.
            require(params.host.none { it in "/?&=#()" || it.isWhitespace() }) { "Enter a valid database hostname." }
            val host = if (params.host.contains(':')) "[${params.host.removeSurrounding("[", "]")}]" else params.host
            DatabaseSocketFactory.forwardPort.set(forwardPort)
            try {
                val connection = org.mariadb.jdbc.Driver().connect("jdbc:mariadb://$host:${params.port}/", properties)
                if (params.database.isNotBlank()) connection.catalog = params.database
                DatabaseTerminalSession(connection, checkNotNull(DatabaseSocketFactory.connectedSocket.get()), params.database)
            } catch (error: Exception) {
                DatabaseSocketFactory.connectedSocket.get()?.close()
                throw error
            } finally {
                DatabaseSocketFactory.forwardPort.remove()
                DatabaseSocketFactory.connectedSocket.remove()
            }
        }
    }
}
