package com.focusflow.enforcement

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Runs the real firewall and watchdog script text in real Windows PowerShell 5.1.
 *
 * The four NetFirewall cmdlets are replaced by in-memory functions (PowerShell prefers a function
 * over a cmdlet of the same name), so nothing touches this machine's firewall and no admin rights
 * are needed. Everything else is the production path: the command line, the process, the script
 * text and how FocusFlow decodes what comes back.
 */
class FirewallScriptsInWindowsPowerShellTest {

    private val dollar = "$"

    /** Latin with an umlaut, Devanagari, Cyrillic and Japanese: folders people really have. */
    private val nonEnglishPath =
        "C:\\Users\\J\u00FCrgen\\\u0910\u092A\\\u041F\u0440\u043E\u0433\\\u30A2\u30D7\u30EA\\app.exe"

    /** Every character PowerShell accepts as a single quote. */
    private val quoteCharacters = listOf('\'', '\u2018', '\u2019', '\u201A', '\u201B')

    private val stubs = """
        ${dollar}global:ffRules = @{}
        function Remove-NetFirewallRule { param(${dollar}DisplayName) ${dollar}global:ffRules.Remove(${dollar}DisplayName) }
        function New-NetFirewallRule { param(${dollar}DisplayName, ${dollar}Direction, ${dollar}Action, ${dollar}Program, ${dollar}Profile, ${dollar}Enabled) ${dollar}global:ffRules[${dollar}DisplayName] = ${dollar}Program }
        function Get-NetFirewallRule { param(${dollar}DisplayName) foreach (${dollar}k in @(${dollar}global:ffRules.Keys)) { New-Object PSObject -Property @{ DisplayName = ${dollar}k; Enabled = 'True'; Direction = 'Outbound'; Action = 'Block'; Program = ${dollar}global:ffRules[${dollar}k] } } }
        function Get-NetFirewallApplicationFilter { [CmdletBinding()] param([Parameter(ValueFromPipeline=${dollar}true)]${dollar}Rule) process { New-Object PSObject -Property @{ Program = ${dollar}Rule.Program } } }
    """.trimIndent()

    private class StubbedFirewall(private val prelude: String) : PsScriptRunner {
        private val real = PowerShellRunner()
        val outputs = mutableListOf<String>()

        override fun run(script: String, timeoutSec: Long): PsResult =
            real.run(prelude + "\n" + script, timeoutSec).also { outputs += it.output }

        override fun cancel() = real.cancel()
    }

    private fun onWindows() = assumeTrue(
        System.getProperty("os.name").orEmpty().startsWith("Windows"),
        "Skipped: needs Windows PowerShell"
    )

    @Test
    fun aRuleForAProgramInANonEnglishFolderIsConfirmed() {
        onWindows()
        val backend = PowerShellFirewallBackend(StubbedFirewall(stubs))

        val confirmed = backend.apply(listOf(FirewallRule("app.exe", nonEnglishPath)))

        assertEquals(setOf("app.exe"), confirmed)
    }

    @Test
    fun theProgramPathReadFromTheFirewallKeepsNonEnglishCharacters() {
        onWindows()
        // The path is built inside PowerShell from character codes, so only the way back is tested.
        val codes = nonEnglishPath.map { it.code }.joinToString(",")
        val seeded = stubs + "\n${dollar}global:ffRules['FocusFlow_Block_app'] = -join [char[]]($codes)"
        val backend = PowerShellFirewallBackend(StubbedFirewall(seeded))

        assertEquals(mapOf<String, String?>("app.exe" to nonEnglishPath), backend.readActive())
    }

    @Test
    fun aFolderNameWithACurlyApostropheDoesNotBreakTheBatch() {
        onWindows()
        val backend = PowerShellFirewallBackend(StubbedFirewall(stubs))

        val confirmed = backend.apply(
            listOf(
                FirewallRule("game.exe", "C:\\Games\\Assassin\u2019s Creed\\game.exe"),
                FirewallRule("plain.exe", "C:\\Apps\\plain.exe")
            )
        )

        assertEquals(setOf("game.exe", "plain.exe"), confirmed)
    }

    @Test
    fun aQuoteCharacterInAPathCannotRunCommands() {
        onWindows()
        for (quote in quoteCharacters) {
            val firewall = StubbedFirewall(stubs)
            val path = "C:\\x$quote; Write-Output FF_INJECTED; $quote\\a.exe"

            val confirmed = PowerShellFirewallBackend(firewall).apply(listOf(FirewallRule("a.exe", path)))

            val label = "quote U+%04X".format(quote.code)
            assertFalse(firewall.outputs.single().lines().any { it.trim() == "FF_INJECTED" }, label)
            assertEquals(setOf("a.exe"), confirmed, label)
        }
    }

    @Test
    fun aRuleWhoseNameHasACurlyApostropheCanBeRemoved() {
        onWindows()
        val backend = PowerShellFirewallBackend(StubbedFirewall(stubs))

        assertTrue(backend.remove(listOf("assassin\u2019s.exe")))
    }

    @Test
    fun theWatchdogScriptHoldsTheExactProgramPathForEveryQuoteCharacter() {
        onWindows()
        val path = "C:\\Users\\a" + quoteCharacters.joinToString("b") + "c\\FocusFlow.exe"
        val assignment = WatchdogScript.script(path).lineSequence().first()
        val script = File.createTempFile("ff-watchdog-literal", ".ps1")
        try {
            // Written the way the watchdog is written, and run from a file as Task Scheduler runs it.
            script.writeBytes(
                WatchdogScript.scriptBytes(
                    assignment + "\n" +
                        "[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes(${dollar}exe))\n"
                )
            )
            val result = SystemCommand.run(
                listOf(
                    SystemTools.powerShell(), "-NoProfile", "-NonInteractive",
                    "-ExecutionPolicy", "Bypass", "-File", script.absolutePath
                ),
                timeoutSec = 60
            )

            assertTrue(result.ok, result.output)
            assertEquals(path, String(Base64.getDecoder().decode(result.output.trim()), Charsets.UTF_8))
        } finally {
            script.delete()
        }
    }
}
