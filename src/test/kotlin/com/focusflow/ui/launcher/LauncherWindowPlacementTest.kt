package com.focusflow.ui.launcher

import com.focusflow.enforcement.User32Extra
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Focus Launcher window covered only the top-left part of a display that uses Windows
 * scaling above 100%. AWT reports screen bounds in scaled units (1280 x 720 for a 1920 x 1080
 * screen at 150%), but SetWindowPos takes physical pixels, so passing the AWT bounds to
 * SetWindowPos shrank the full-screen window to 1280 x 720 pixels in the corner. Making a window
 * topmost must therefore never carry a size or a position; AWT owns those, in its own units.
 */
class LauncherWindowPlacementTest {

    @Test
    fun makingTheLauncherTopmostNeverMovesOrResizesIt() {
        listOf(true, false).forEach { activate ->
            val flags = launcherTopmostFlags(activate)
            assertEquals(User32Extra.SWP_NOMOVE, flags and User32Extra.SWP_NOMOVE, "activate=$activate must keep the position")
            assertEquals(User32Extra.SWP_NOSIZE, flags and User32Extra.SWP_NOSIZE, "activate=$activate must keep the size")
            assertTrue(flags and User32Extra.SWP_SHOWWINDOW != 0)
        }
    }

    @Test
    fun onlyTheBackgroundOverlayAvoidsTakingFocus() {
        assertEquals(0, launcherTopmostFlags(activate = true) and User32Extra.SWP_NOACTIVATE)
        assertEquals(User32Extra.SWP_NOACTIVATE, launcherTopmostFlags(activate = false) and User32Extra.SWP_NOACTIVATE)
    }
}
