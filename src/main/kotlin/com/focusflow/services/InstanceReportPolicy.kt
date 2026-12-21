package com.focusflow.services

/** How many failed attempts in a row a "slow or silent holder" reason must last before it is reported. */
private const val SLOW_HOLDER_ATTEMPTS_BEFORE_REPORT = 3

/**
 * How many polls in a row (1.5 s apart, so about 45 s) a holder may keep saying "I am closing" before
 * it is reported as stuck. A normal quit takes a few seconds.
 */
private const val STUCK_CLOSING_POLLS_BEFORE_REPORT = 30

/** CrashReporter keeps only this many characters of a report message. */
private const val REPORT_LIMIT_CHARS = 240

/**
 * Whether the startup-lock problem seen on attempt number [consecutiveFailures] (1 = the first
 * failed retry) is worth a report.
 *
 * A problem on this machine (the lock folder or file, this process's own handoff port) does not fix
 * itself in seconds, so it is reported at once. A holder that is merely slow or briefly silent does:
 * v2.0.8 reported every such case on the first failed attempt as a "Critical Silent Error", including
 * a FocusFlow that was only slow to start. Those now wait for [SLOW_HOLDER_ATTEMPTS_BEFORE_REPORT]
 * failed attempts in a row (each one is followed by a 10 s pause, so about half a minute). A holder
 * that says it is quitting is expected to be gone in seconds; one that still says so after
 * [STUCK_CLOSING_POLLS_BEFORE_REPORT] polls is stuck and is reported (v2.0.8 waited for it forever
 * and said nothing). The expected wait of the administrator relaunch is never reported.
 */
internal fun shouldReportInstanceFailure(reason: InstanceFailureReason?, consecutiveFailures: Int): Boolean =
    when (reason) {
        InstanceFailureReason.HANDOFF_WAIT -> false

        InstanceFailureReason.HOLDER_EXITING -> consecutiveFailures >= STUCK_CLOSING_POLLS_BEFORE_REPORT

        InstanceFailureReason.LOCK_DIR_FAILED,
        InstanceFailureReason.LOCK_FILE_OPEN_FAILED,
        InstanceFailureReason.SERVER_BIND_FAILED,
        InstanceFailureReason.PORT_FILE_WRITE_FAILED,
        null -> consecutiveFailures >= 1

        InstanceFailureReason.PORT_FILE_MISSING,
        InstanceFailureReason.PORT_FILE_INVALID,
        InstanceFailureReason.CONNECT_FAILED,
        InstanceFailureReason.NO_REPLY,
        InstanceFailureReason.BAD_REPLY -> consecutiveFailures >= SLOW_HOLDER_ATTEMPTS_BEFORE_REPORT
    }

/**
 * The telemetry text for a startup-lock problem. Reason, exception class and environment always
 * fit; the detail is shortened first when the whole text would pass [REPORT_LIMIT_CHARS].
 */
internal fun instanceFailureReport(
    failure: InstanceFailure?,
    environment: InstanceEnvironment,
    consecutiveFailures: Int
): String {
    val lead = if (failure?.reason == InstanceFailureReason.HOLDER_EXITING) {
        "Previous FocusFlow still closing after $consecutiveFailures checks."
    } else {
        "Startup lock unavailable (retry $consecutiveFailures)."
    }
    val head = "$lead Reason: ${failure?.summary ?: "UNKNOWN"}. Env: ${environment.summary}."
    val detail = failure?.detail?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    if (detail.isEmpty()) return head.take(REPORT_LIMIT_CHARS)

    val label = " Detail: "
    val room = REPORT_LIMIT_CHARS - head.length - label.length - 1
    if (room < 8) return head.take(REPORT_LIMIT_CHARS)
    return head + label + detail.take(room) + "."
}
