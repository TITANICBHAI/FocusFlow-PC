package com.focusflow.ui.launcher

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.rememberWindowState
import com.focusflow.enforcement.User32Extra
import com.focusflow.enforcement.EnforcementLog
import com.focusflow.enforcement.LauncherWindowRegistry
import com.focusflow.enforcement.isWindows
import com.focusflow.services.FocusLauncherService
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.WinDef
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import javax.swing.JFrame
import kotlinx.coroutines.delay

/**
 * Hosts one undecorated fullscreen launcher window per monitor. The primary
 * screen gets the interactive launcher; secondary screens show a lock screen.
 */
@Composable
fun LauncherWindowHost() {
    val isActive by FocusLauncherService.isActive.collectAsState()
    if (!isActive) return

    val environment = remember { GraphicsEnvironment.getLocalGraphicsEnvironment() }
    val screens = remember { environment.screenDevices.toList() }
    val primaryBounds = remember {
        environment.defaultScreenDevice.defaultConfiguration.bounds
    }

    screens.forEach { screen ->
        val bounds = screen.defaultConfiguration.bounds
        key(bounds.x, bounds.y) {
            LauncherWindowForScreen(
                bounds = bounds,
                isPrimary = bounds == primaryBounds
            )
        }
    }
}

@Composable
private fun LauncherWindowForScreen(bounds: Rectangle, isPrimary: Boolean) {
    val overlayVisible by FocusLauncherService.overlayVisible.collectAsState()
    val overlayShouldActivate by FocusLauncherService.overlayShouldActivate.collectAsState()
    val breakActive by FocusLauncherService.breakActive.collectAsState()
    val windowState = rememberWindowState(
        placement = WindowPlacement.Floating,
        position = WindowPosition(bounds.x.dp, bounds.y.dp),
        size = DpSize(bounds.width.dp, bounds.height.dp)
    )
    val shouldBeTopmost = overlayVisible && !breakActive

    Window(
        onCloseRequest = { },
        state = windowState,
        undecorated = true,
        alwaysOnTop = shouldBeTopmost,
        resizable = false,
        focusable = true,
        title = "FocusFlow Launcher"
    ) {
        var launcherHandle by remember(window) { mutableStateOf<Long?>(null) }

        LaunchedEffect(Unit) {
            (window as? JFrame)?.defaultCloseOperation = JFrame.DO_NOTHING_ON_CLOSE
        }

        LaunchedEffect(window) {
            repeat(20) {
                val rawHandle = try {
                    Native.getComponentPointer(window)?.let(Pointer::nativeValue)
                } catch (_: Throwable) {
                    null
                }
                if (rawHandle != null && rawHandle != 0L) {
                    launcherHandle = rawHandle
                    return@LaunchedEffect
                }
                delay(50)
            }
        }

        DisposableEffect(launcherHandle) {
            val handle = launcherHandle
            if (isWindows && handle != null) LauncherWindowRegistry.register(handle)
            onDispose {
                if (isWindows && handle != null) LauncherWindowRegistry.unregister(handle)
            }
        }

        LaunchedEffect(shouldBeTopmost, overlayShouldActivate, launcherHandle) {
            if (!isWindows) return@LaunchedEffect
            val hwnd = launcherHandle?.let { WinDef.HWND(Pointer(it)) } ?: return@LaunchedEffect

            if (shouldBeTopmost) {
                // No size and no position here: AWT bounds are in scaled units and SetWindowPos
                // takes physical pixels, so using them shrank the window on a display scaled
                // above 100%. AWT sets the bounds below, in its own units.
                User32Extra.INSTANCE.SetWindowPos(
                    hwnd,
                    User32Extra.HWND_TOPMOST,
                    0,
                    0,
                    0,
                    0,
                    launcherTopmostFlags(overlayShouldActivate)
                )
            } else {
                User32Extra.INSTANCE.SetWindowPos(
                    hwnd,
                    User32Extra.HWND_NOTOPMOST,
                    0,
                    0,
                    0,
                    0,
                    User32Extra.SWP_NOACTIVATE or
                        User32Extra.SWP_NOMOVE or
                        User32Extra.SWP_NOSIZE
                )
            }
        }

        // Keep the window on its monitor and full size. Both rectangles are in AWT units, so this
        // is correct at any Windows scale; the log line records both for later diagnosis.
        LaunchedEffect(window, shouldBeTopmost, overlayShouldActivate) {
            val actual = window.bounds
            if (actual != bounds) {
                window.bounds = bounds
                EnforcementLog.info(
                    "LauncherWindow",
                    "corrected bounds from ${actual.width}x${actual.height}@${actual.x},${actual.y} " +
                        "to ${bounds.width}x${bounds.height}@${bounds.x},${bounds.y} " +
                        "scale=${window.graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0}"
                )
            }
        }

        LauncherTheme {
            if (isPrimary) LauncherContent() else SecondaryScreenLock()
        }
    }
}

/**
 * Flags for making the launcher window topmost. Never includes a size or a position (see the
 * comment at the call site). [activate] false is the background overlay, which must not steal focus.
 */
internal fun launcherTopmostFlags(activate: Boolean): Int =
    User32Extra.SWP_SHOWWINDOW or
        User32Extra.SWP_NOMOVE or
        User32Extra.SWP_NOSIZE or
        (if (activate) 0 else User32Extra.SWP_NOACTIVATE)
