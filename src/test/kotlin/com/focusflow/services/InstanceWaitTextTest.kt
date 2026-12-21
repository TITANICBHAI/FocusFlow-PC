package com.focusflow.services

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The "waiting" window that a launch shows while it cannot take the startup lock.
 *
 * v2.0.8 told the user "No other FocusFlow is involved" and "This window will retry automatically",
 * and said nothing about the thing that matters most to someone who installed an app blocker:
 * a copy of FocusFlow that has not started is not blocking anything. On the PC that reported
 * LOCK_FILE_OPEN_FAILED 17 times that was true for more than an hour.
 *
 * Since this launch now asks a possible holder before it gives up, "no other FocusFlow is involved"
 * is no longer something it knows for a lock file it cannot open: it only knows that none answered.
 */
class InstanceWaitTextTest {

    private val problemsOnThisMachine = listOf(
        InstanceFailureReason.LOCK_DIR_FAILED,
        InstanceFailureReason.LOCK_FILE_OPEN_FAILED,
        InstanceFailureReason.SERVER_BIND_FAILED,
        InstanceFailureReason.PORT_FILE_WRITE_FAILED
    )

    @Test
    fun aProblemOnThisMachineSaysThatNothingIsBeingBlockedYet() {
        problemsOnThisMachine.forEach { reason ->
            val message = instanceWaitText(reason).message
            assertTrue("not blocking" in message.lowercase(), "$reason: $message")
        }
    }

    @Test
    fun aLockFileThatCannotBeOpenedSaysNoOtherFocusFlowAnsweredInsteadOfInvolved() {
        listOf(InstanceFailureReason.LOCK_DIR_FAILED, InstanceFailureReason.LOCK_FILE_OPEN_FAILED).forEach { reason ->
            val message = instanceWaitText(reason).message
            assertFalse("No other FocusFlow is involved" in message, "$reason: $message")
            assertTrue("No other FocusFlow answered" in message, "$reason: $message")
        }
    }

    @Test
    fun aHolderThatIsClosingDoesNotClaimThatBlockingIsOff() {
        val message = instanceWaitText(InstanceFailureReason.HOLDER_EXITING).message
        assertFalse("not blocking" in message.lowercase(), message)
    }
}
