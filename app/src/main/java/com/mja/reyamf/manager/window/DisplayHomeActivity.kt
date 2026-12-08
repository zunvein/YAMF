package com.mja.reyamf.manager.window

import android.app.Activity

/**
 * Home activity of a YAMF VirtualDisplay.
 *
 * Android starts a home task on every display. Without this activity the resolver picks
 * `com.android.launcher3` on this phone (the OEM launcher does not register for secondary
 * displays), so a full launcher process runs behind every floating window. This one draws
 * nothing on purpose: the window closes when its app's task ends, so the home is only the
 * empty base of the display.
 */
class DisplayHomeActivity : Activity()
