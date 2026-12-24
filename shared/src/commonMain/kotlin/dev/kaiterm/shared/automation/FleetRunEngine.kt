package dev.kaiterm.shared.automation

import dev.kaiterm.shared.settings.staggerMillis
import dev.kaiterm.shared.settings.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** One host in a Fleet Runbook run: how its connection went, then how its action went (statuses are the [FleetRun] constants). */
@Serializable
data class FleetHostResult(
    val name: String,
    val status: String,
    val output: String = "",
    val error: String = "",
    val connectionStatus: String = FleetRun.PENDING,
    val connectionError: String = ""
) {
    /** What the result row shows: the error, then the output. */
    fun details(): String = listOf(error, output).filter(String::isNotBlank).joinToString("\n").ifBlank { if (status == FleetRun.PASSED) "Finished." else "" }
}

@Serializable
data class FleetRunState(val status: String = IDLE, val results: List<FleetHostResult> = emptyList()) {
    /** The "Connection" group: one row per host. */
    fun connectionResults(): List<FleetHostResult> = results.map {
        FleetHostResult(it.name, it.connectionStatus, if (it.connectionStatus == FleetRun.PASSED) "Connected." else "", it.connectionError)
    }

    /** Both groups' statuses together, for the run's summary line. */
    fun allStatuses(): List<String> = connectionResults().map { it.status } + results.map { it.status }
    val busy: Boolean get() = status == FleetRun.RUNNING || status == CANCELLING

    companion object {
        const val IDLE = "idle"
        const val COMPLETED = "completed"
        const val CANCELLING = "cancelling"
        const val CANCELLED = "cancelled"
    }
}

/** Connects to one host, runs the action, closes the connection, and reports. [onConnected] is called once the shell is ready. */
fun interface FleetTargetRunner {
    suspend fun run(connection: JsonObject, action: JsonObject, onConnected: () -> Unit): FleetHostResult
}

/**
 * The Fleet Runbook run every app uses: the desktop's order (one host at a time, [staggerMillis] apart), statuses, skip rules and
 * cancellation. The platform supplies the connection and the shell through [FleetTargetRunner] and shows each [onState].
 */
class FleetRunEngine(private val onState: (FleetRunState) -> Unit) {
    private var state = FleetRunState()

    private fun set(next: FleetRunState) { state = next; onState(next) }

    private fun updateResult(index: Int, transform: (FleetHostResult) -> FleetHostResult) =
        set(state.copy(results = state.results.mapIndexed { i, item -> if (i == index) transform(item) else item }))

    private fun failed(name: String, message: String) =
        set(FleetRunState(FleetRun.FAILED, listOf(FleetHostResult(name, FleetRun.FAILED, error = message, connectionStatus = FleetRun.SKIPPED, connectionError = FleetRun.NOT_STARTED))))

    fun markCancelling() = set(state.copy(status = FleetRunState.CANCELLING))

    /** Runs [runbook] against [document]; returns when every host is done, or after cancellation (which it rethrows). */
    suspend fun run(runbook: JsonObject, document: JsonObject, runner: FleetTargetRunner) {
        val targets = resolveRunbookTargets(runbook, (document["connections"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject })
        val action = (document["config"]?.jsonObject?.get("ssh_actions") as? JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }.firstOrNull { it.text("uuid") == runbook.text("action_uuid") }
        if (targets.isEmpty() || action == null) return failed(runbook.text("name"), FleetRun.validationMessage(targets.isEmpty()))
        set(FleetRunState(FleetRun.RUNNING, targets.map { FleetHostResult(connectionLabel(it), FleetRun.PENDING) }))
        val staggerMs = (document["config"] as? JsonObject ?: JsonObject(emptyMap())).staggerMillis()
        var anyFailed = false
        try {
            for ((index, connection) in targets.withIndex()) {
                currentCoroutineContext().ensureActive()
                updateResult(index) { it.copy(connectionStatus = FleetRun.RUNNING) }
                val result = runner.run(connection, action) { updateResult(index) { it.copy(connectionStatus = FleetRun.PASSED, status = FleetRun.RUNNING) } }
                updateResult(index) { it.copy(output = result.output, connectionError = result.connectionError) }
                currentCoroutineContext().ensureActive()
                updateResult(index) { result.copy(name = it.name) }
                anyFailed = anyFailed || result.status == FleetRun.FAILED || result.connectionStatus == FleetRun.FAILED
                if (staggerMs > 0 && index < targets.lastIndex) delay(staggerMs)
            }
            set(state.copy(status = if (anyFailed) FleetRun.FAILED else FleetRunState.COMPLETED))
        } catch (cancelled: CancellationException) {
            set(FleetRunState(FleetRunState.CANCELLED, state.results.map {
                it.copy(
                    status = FleetRun.cancel(it.status),
                    error = if (FleetRun.cancel(it.status) != it.status) FleetRun.CANCELLED else it.error,
                    connectionStatus = FleetRun.cancel(it.connectionStatus),
                    connectionError = if (FleetRun.cancel(it.connectionStatus) != it.connectionStatus) FleetRun.CANCELLED else it.connectionError
                )
            }))
            throw cancelled
        }
    }

    companion object {
        /** The result of a host that never connected. */
        fun notConnected(connectionError: String) =
            FleetHostResult("", FleetRun.SKIPPED, error = FleetRun.HOST_NOT_CONNECTED, connectionStatus = FleetRun.FAILED, connectionError = connectionError)

        fun passed(output: String) = FleetHostResult("", FleetRun.PASSED, output.ifBlank { "Finished." }, connectionStatus = FleetRun.PASSED)
        fun actionFailed(output: String, error: String) = FleetHostResult("", FleetRun.FAILED, output, error, connectionStatus = FleetRun.PASSED)
        fun localOnly() = FleetHostResult("", FleetRun.SKIPPED, error = FleetRun.LOCAL_DESKTOP_ONLY, connectionStatus = FleetRun.SKIPPED, connectionError = FleetRun.NOT_STARTED)
    }
}
