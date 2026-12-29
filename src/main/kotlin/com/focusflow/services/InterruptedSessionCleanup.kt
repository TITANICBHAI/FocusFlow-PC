package com.focusflow.services

import java.time.LocalDateTime

object InterruptedSessionCleanup {
    fun closeExpired(ids: Set<String>, now: LocalDateTime = LocalDateTime.now()): Set<String> = ids
}
