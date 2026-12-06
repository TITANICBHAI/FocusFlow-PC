package com.focusflow

import com.focusflow.i18n.AppLanguage
import com.focusflow.i18n.AppStrings
import com.focusflow.i18n.LocalizationManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Cheap regression guards for two earlier telemetry families that had no test at all.
 * They are written after the fixes (so they were never red); they only prove the fixed state still holds.
 *
 * - v1.0.5, 9 events: `ClassFormatError: Too many arguments in method signature` in AppStrings. The JVM
 *   allows at most 255 argument slots per method. Loading every language's strings also forces
 *   the Translations file-level initialiser, which is where the error was thrown.
 * - v1.1.5, 1 event: `IllegalArgumentException: Resource focusflow_256.png not found`.
 */
class EarlierVersionRegressionGuardTest {

    @Test
    fun everyLanguageLoadsItsStringTableWithoutAClassFormatError() {
        val original = LocalizationManager.currentLanguage
        try {
            for (language in AppLanguage.values()) {
                LocalizationManager.setLanguage(language)
                assertNotNull(LocalizationManager.strings, "no strings for ${language.code}")
            }
        } finally {
            LocalizationManager.setLanguage(original)
        }
    }

    @Test
    fun stringTableClassesStayUnderTheJvmArgumentLimit() {
        // Each long or double argument takes two slots; every other argument takes one. 255 is the hard limit
        // and the instance receiver also uses a slot, so keep a margin.
        val tooBig = AppStrings::class.java.declaredConstructors
            .filter { constructor ->
                constructor.parameterTypes.sumOf { if (it == Long::class.javaPrimitiveType || it == Double::class.javaPrimitiveType) 2 else 1 } > 250
            }
        assertEquals(emptyList(), tooBig.map { it.toString() }, "AppStrings constructor is close to the JVM 255-argument limit")
    }

    @Test
    fun theWindowAndTrayIconResourceIsOnTheClasspath() {
        val stream = Thread.currentThread().contextClassLoader?.getResourceAsStream("focusflow_256.png")
        assertNotNull(stream, "focusflow_256.png is not packaged; Main.kt and SystemTrayManager.kt load it by name").close()
    }
}
