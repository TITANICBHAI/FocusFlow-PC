package com.focusflow.services

/** What the "waiting for another instance" screen says. */
internal data class InstanceWaitText(val title: String, val message: String, val details: String)

/**
 * The screen used to say "Another FocusFlow process holds the startup lock" for every reason, but
 * four of the reasons involve no other process (the lock folder or file, or this process's own
 * handoff port). The text now follows [InstanceFailureReason].
 */
internal fun instanceWaitText(reason: InstanceFailureReason?): InstanceWaitText = when (reason) {
    InstanceFailureReason.HOLDER_EXITING -> InstanceWaitText(
        "FocusFlow is closing",
        "The previous FocusFlow is still closing. This window will start as soon as it has finished.",
        "The previous instance still holds the startup lock and said it is quitting. This is expected and needs no action."
    )
    InstanceFailureReason.LOCK_DIR_FAILED, InstanceFailureReason.LOCK_FILE_OPEN_FAILED -> InstanceWaitText(
        "FocusFlow cannot reach its startup lock",
        "FocusFlow could not create or open its startup lock file, so it has not started and is not blocking anything yet. " +
            "No other FocusFlow answered. This window will retry automatically.",
        "Reason: ${reason.name}. Check that the FocusFlow data folder is writable and that antivirus is not blocking it."
    )
    InstanceFailureReason.SERVER_BIND_FAILED, InstanceFailureReason.PORT_FILE_WRITE_FAILED -> InstanceWaitText(
        "FocusFlow cannot finish its startup check",
        "FocusFlow took its startup lock but could not open its local handoff port, so it has not started and is not blocking anything yet. " +
            "No other FocusFlow is involved. This window will retry automatically.",
        "Reason: ${reason.name}. A firewall or security tool may be blocking local loopback sockets."
    )
    InstanceFailureReason.HANDOFF_WAIT -> InstanceWaitText(
        "Waiting for another instance",
        "FocusFlow is waiting for the previous instance to finish switching to administrator mode.",
        "The previous instance still holds the startup lock."
    )
    InstanceFailureReason.PORT_FILE_MISSING, InstanceFailureReason.PORT_FILE_INVALID -> InstanceWaitText(
        "Waiting for another instance",
        "Another FocusFlow process holds the startup lock but has not published its local port yet. This window will retry automatically.",
        "Reason: ${reason.name}. The other process may still be starting, or may have stopped without cleaning up."
    )
    InstanceFailureReason.CONNECT_FAILED, InstanceFailureReason.NO_REPLY, InstanceFailureReason.BAD_REPLY -> InstanceWaitText(
        "Waiting for another instance",
        "Another FocusFlow process holds the startup lock but did not respond to the local show request. This window will retry automatically.",
        "Reason: ${reason.name}. Close the other FocusFlow process or retry after it exits."
    )
    null -> InstanceWaitText(
        "Waiting for another instance",
        "FocusFlow could not confirm that it is the only running instance. This window will retry automatically.",
        "No reason was recorded."
    )
}
