package dev.kaiterm.shared.automation

/** How a Fleet Runbook run is reported: the desktop's statuses, messages and roll-ups, used by every app. */
object FleetRun {
    const val PENDING = "pending"
    const val RUNNING = "running"
    const val PASSED = "passed"
    const val FAILED = "failed"
    const val SKIPPED = "skipped"

    const val NO_TARGETS = "This runbook does not currently resolve to any SSH hosts."
    const val NO_ACTION = "The selected action is no longer available."
    const val HOST_NOT_CONNECTED = "Skipped because this host did not connect."
    const val EARLIER_ACTION_FAILED = "Skipped because an earlier action failed on this host."
    const val CANCELLED = "Cancelled before this action finished."
    const val NOT_STARTED = "Connection was not started."
    const val LOCAL_DESKTOP_ONLY = "Local runbook actions are desktop-only."

    fun validationMessage(noTargets: Boolean) = if (noTargets) NO_TARGETS else NO_ACTION

    fun summary(statuses: List<String>) =
        "${statuses.count { it == PASSED }} passed · ${statuses.count { it == SKIPPED }} skipped · ${statuses.count { it == FAILED }} failed"

    fun aggregate(statuses: List<String>): String = when {
        FAILED in statuses -> FAILED
        SKIPPED in statuses -> SKIPPED
        statuses.all { it == PASSED } -> PASSED
        RUNNING in statuses -> RUNNING
        else -> PENDING
    }

    /** What a cancelled run leaves behind: unfinished rows become skipped with the reason. */
    fun cancel(status: String): String = if (status == PENDING || status == RUNNING) SKIPPED else status
}
