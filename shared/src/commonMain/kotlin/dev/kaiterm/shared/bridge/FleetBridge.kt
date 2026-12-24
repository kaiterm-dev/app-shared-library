package dev.kaiterm.shared.bridge

import dev.kaiterm.shared.automation.FleetHostResult
import dev.kaiterm.shared.automation.FleetRun
import dev.kaiterm.shared.automation.FleetRunEngine
import dev.kaiterm.shared.automation.FleetRunState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** One host of a runbook run, done by the iOS app: connect, run the action, close. Returns a [FleetBridge] result as JSON text. */
interface FleetHostRunner {
    @Throws(Exception::class)
    suspend fun run(connectionJson: String, actionJson: String, onConnected: () -> Unit): String

    /** The run was stopped: abandon the host in progress. */
    fun cancel()
}

/**
 * Receives the run's state every time it changes, on any thread, as JSON text:
 * `{status, busy, summary, connections: [{name, status, details}], actions: [...]}`.
 */
interface FleetListener {
    fun onState(stateJson: String)
}

/** The Fleet Runbook run for iOS: the engine every app runs, with the connection and the shell supplied by Swift through [FleetHostRunner]. */
class FleetBridge(private val listener: FleetListener) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engine = FleetRunEngine { listener.onState(describe(it)) }
    private var job: Job? = null
    private var runner: FleetHostRunner? = null

    val running: Boolean get() = job?.isActive == true

    @Throws(Exception::class)
    fun start(runbookJson: String, documentJson: String, runner: FleetHostRunner) {
        if (running) return
        val runbook = json.parseToJsonElement(runbookJson).jsonObject
        val document = json.parseToJsonElement(documentJson).jsonObject
        this.runner = runner
        job = scope.launch {
            try {
                engine.run(runbook, document) { connection, action, onConnected ->
                    json.decodeFromString<FleetHostResult>(runner.run(connection.toString(), action.toString(), onConnected))
                }
            } catch (_: CancellationException) {
            }
        }
    }

    fun stop() {
        engine.markCancelling()
        job?.cancel()
        runner?.cancel()
    }

    private fun describe(state: FleetRunState): String {
        fun rows(results: List<FleetHostResult>) = buildJsonArray {
            results.forEach { add(buildJsonObject { put("name", it.name); put("status", it.status); put("details", it.details()) }) }
        }
        return buildJsonObject {
            put("status", state.status)
            put("busy", state.busy)
            put("summary", FleetRun.summary(state.allStatuses()))
            put("connections", rows(state.connectionResults()))
            put("actions", rows(state.results))
        }.toString()
    }

    /** Results a host runner reports, as JSON text. */
    fun passed(output: String): String = json.encodeToString(FleetRunEngine.passed(output))
    fun actionFailed(output: String, error: String): String = json.encodeToString(FleetRunEngine.actionFailed(output, error))
    fun notConnected(connectionError: String): String = json.encodeToString(FleetRunEngine.notConnected(connectionError))
    fun localOnly(): String = json.encodeToString(FleetRunEngine.localOnly())
}
