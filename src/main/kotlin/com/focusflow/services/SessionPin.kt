package com.focusflow.services

import com.focusflow.data.Database
import com.focusflow.data.requireSuccess
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/**
 * SessionPin
 *
 * SHA-256 PIN gate (8–28 characters) that must be satisfied before ending a session.
 * Every focus-mode session auto-generates a new PIN via autoGenerate().
 * The plain-text PIN is returned once (so the UI can show it) and never
 * stored — only the SHA-256 hash is persisted.
 */
sealed interface SessionStartPin {
    object OwnPin : SessionStartPin
    data class OneTime(val pin: String) : SessionStartPin
    object None : SessionStartPin
}

object SessionPin {

    private const val KEY = "session_pin_hash"

    /** Says whose PIN is stored under [KEY]: chosen by the user, or made for one session. */
    private const val OWNER_KEY = "session_pin_owner"
    private const val OWNER_USER = "user"
    private const val OWNER_ONE_TIME = "one-time"
    private val generation = AtomicInteger()

    /**
     * The hash of the PIN the user chose in Settings, or null. A stored hash with no owner mark
     * comes from an older version, where it could be the random PIN of a finished session that
     * nobody remembers, so it is not treated as the user's own.
     */
    @Synchronized
    fun ownPinHash(): String? {
        val hash = (Database.readSetting(KEY) as? Database.SettingRead.Present)?.value
        if (hash.isNullOrBlank()) return null
        return when (val owner = Database.readSetting(OWNER_KEY)) {
            is Database.SettingRead.Present -> hash.takeIf { owner.value == OWNER_USER }
            Database.SettingRead.Absent -> null
            is Database.SettingRead.Unreadable -> hash
        }
    }

    /** Changes every time a one-time PIN is made; see [discardOneTime]. */
    fun currentGeneration(): Int = generation.get()

    /**
     * Forget the PIN of a finished session. The user's own PIN stays. Pass [ifGeneration] when
     * this runs later than the session ended, so it cannot remove a newer session's PIN.
     */
    @Synchronized
    fun discardOneTime(ifGeneration: Int? = null) {
        if (ifGeneration != null && ifGeneration != generation.get()) return
        if (state() != PinState.SET || ownPinHash() != null) return
        clearForced()
    }

    /**
     * Get the PIN ready for a session about to start. The user's own PIN is never replaced or
     * erased. A one-time PIN is made only when they have none and asked for one.
     */
    @Synchronized
    fun prepareForSession(requirePin: Boolean): SessionStartPin {
        if (ownPinHash() != null) return SessionStartPin.OwnPin
        if (requirePin) return SessionStartPin.OneTime(autoGenerate())
        clearForced()
        return SessionStartPin.None
    }

    fun state(): PinState = PinPolicy.stateOf(Database.readSetting(KEY))

    /** Unknown storage is treated as configured so security gates remain closed. */
    fun isSet(): Boolean = state() != PinState.NOT_SET

    fun set(rawPin: String) {
        require(rawPin.length in PinPolicy.MIN_LENGTH..PinPolicy.MAX_LENGTH) {
            "PIN must be between ${PinPolicy.MIN_LENGTH} and ${PinPolicy.MAX_LENGTH} characters"
        }
        Database.writeSettings(mapOf(KEY to sha256(rawPin), OWNER_KEY to OWNER_USER))
            .requireSuccess("set Session PIN")
    }

    /**
     * Auto-generate a random 20–28-character alphanumeric PIN, store its hash,
     * and return the plain-text PIN so the UI can display it exactly once.
     * Every call produces a different PIN, so every session is different.
     */
    @Synchronized
    fun autoGenerate(): String {
        val pin = PinPolicy.generate()
        generation.incrementAndGet()
        // Marked before the hash is written, so a new one-time PIN can never pass as the user's own.
        Database.writeSetting(OWNER_KEY, OWNER_ONE_TIME).requireSuccess("generate Session PIN")
        PinPolicy.writeGeneratedHashAndVerifyReadBack(
            KEY,
            sha256(pin),
            "generate Session PIN"
        )
        return pin
    }

    fun verifyResult(rawPin: String): PinVerificationResult =
        PinPolicy.verify(Database.readSetting(KEY), rawPin, ::sha256)

    fun verify(rawPin: String): Boolean =
        verifyResult(rawPin) == PinVerificationResult.ACCEPTED

    fun clearResult(rawPin: String): PinVerificationResult =
        when (val result = verifyResult(rawPin)) {
            PinVerificationResult.ACCEPTED -> {
                Database.writeSetting(KEY, "").requireSuccess("clear Session PIN")
                PinVerificationResult.ACCEPTED
            }
            else -> result
        }

    fun clear(rawPin: String): Boolean =
        clearResult(rawPin) == PinVerificationResult.ACCEPTED

    /** Clear PIN unconditionally (called when a session ends naturally). */
    fun clearForced() {
        Database.writeSetting(KEY, "").requireSuccess("clear Session PIN")
    }

    private fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
