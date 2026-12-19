package com.focusflow.services

/** How many failed attempts in a row a "slow or silent holder" reason must last before it is reported. */
private const val SLOW_HOLDER_ATTEMPTS_BEFORE_REPORT = 3

/** CrashReporter keeps only this many characters of a report message. */
private const val REPORT_LIMIT_CHARS = 240

/**
 * Whether the startup-lock problem seen on attempt number [consecutiveFailures] (1 = the first
 * failed retry) is worth a report.
 *
 * A problem on this machine (the lock folder or file, this process's own handoff port) does not fix
 * itself in seconds, so it is reported at once. A holder that is merely slow or briefly silent does:
 * v2.0.8 reported every such case after about ten seconds as a "Critical Silent Error", including a
 * FocusFlow that was only slow to start. Those wait for [SLOW_HOLDER_ATTEMPTS_BEFORE_REPORT] failed
 * attempts in a row, about 35 seconds. A holder that says it is quitting, and the expected wait of
 * the administrator relaunch, are never reported.
 */
internal fun shouldReportInstanceFailure(reason: InstanceFailureReason?, consecutiveFailures: Int): Boolean =
    when (reason) {
        InstanceFailureReason.HOLDER_EXITING,
        InstanceFailureReason.HANDOFF_WAIT -> false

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
    val head = "Startup lock unavailable (retry $consecutiveFailures). " +
        "Reason: ${failure?.summary ?: "UNKNOWN"}. Env: ${environment.summary}."
    val detail = failure?.detail?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
    if (detail.isEmpty()) return head.take(REPORT_LIMIT_CHARS)

    val label = " Detail: "
    val room = REPORT_LIMIT_CHARS - head.length - label.length - 1
    if (room < 8) return head.take(REPORT_LIMIT_CHARS)
    return head + label + detail.take(room) + "."
}
