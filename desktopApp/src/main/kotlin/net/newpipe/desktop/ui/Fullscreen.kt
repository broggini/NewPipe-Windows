/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import com.sun.jna.Native
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinUser
import java.awt.Window

/**
 * Lets a window cover the whole screen. The fullscreen mode of Compose keeps the title bar on
 * Windows, so this does what browsers do: take away the frame and restore it later.
 */
class Fullscreen(private val window: Window) {
    private var styleBefore = 0
    private var placementBefore: WinUser.WINDOWPLACEMENT? = null
    private val user32 = User32.INSTANCE
    private val handle get() = HWND(Native.getWindowPointer(window))

    fun enter() {
        if (placementBefore != null) return
        val placement = WinUser.WINDOWPLACEMENT()
        val monitor = WinUser.MONITORINFO()
        val nearest = user32.MonitorFromWindow(handle, WinUser.MONITOR_DEFAULTTONEAREST)
        if (!user32.GetWindowPlacement(handle, placement).booleanValue()) return
        if (!user32.GetMonitorInfo(nearest, monitor).booleanValue()) return
        placementBefore = placement
        styleBefore = user32.GetWindowLong(handle, WinUser.GWL_STYLE)
        user32.SetWindowLong(handle, WinUser.GWL_STYLE, styleBefore and WinUser.WS_OVERLAPPEDWINDOW.inv())
        val area = monitor.rcMonitor
        user32.SetWindowPos(
            handle,
            null,
            area.left,
            area.top,
            area.right - area.left,
            area.bottom - area.top,
            WinUser.SWP_NOZORDER or WinUser.SWP_FRAMECHANGED
        )
    }

    fun leave() {
        val placement = placementBefore ?: return
        placementBefore = null
        user32.SetWindowLong(handle, WinUser.GWL_STYLE, styleBefore)
        user32.SetWindowPlacement(handle, placement)
        user32.SetWindowPos(
            handle,
            null,
            0,
            0,
            0,
            0,
            WinUser.SWP_NOMOVE or WinUser.SWP_NOSIZE or WinUser.SWP_NOZORDER or WinUser.SWP_FRAMECHANGED
        )
    }
}
